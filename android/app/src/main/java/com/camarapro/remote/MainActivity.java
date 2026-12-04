package com.camarapro.remote;

import android.Manifest;
import android.app.Activity;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.YuvImage;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Camera;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * CamaraPro Remoto: envia la camara del celular a la PC por WiFi
 * y sirve como control remoto (escenas, grabar, seguimiento, zoom).
 */
@SuppressWarnings("deprecation")
public class MainActivity extends Activity
        implements TextureView.SurfaceTextureListener, Camera.PreviewCallback {

    static final int TCP_PORT = 47800;
    static final int UDP_PORT = 47801;
    static final String MAGIC = "CAMPRO1|";
    static final int[][] SIZES = {{640, 360}, {960, 540}, {1280, 720}};
    static final int[] JPEG_Q = {50, 60, 70};
    static final String[] QUALITY_NAMES = {"Baja", "Media", "Alta"};

    final Handler ui = new Handler(Looper.getMainLooper());
    SharedPreferences prefs;

    // vistas
    TextureView preview;
    TextView statusText, recText;
    EditText ipInput;
    LinearLayout pcList, sceneRow, connectPanel, controlPanel;
    Button trackBtn, recBtn, videoBtn, qualityBtn;
    List<String> lastScenes = new ArrayList<>();
    int lastActiveScene = -1;

    // camara
    Camera camera;
    int camFacing = Camera.CameraInfo.CAMERA_FACING_BACK;
    int camW, camH, frameRotation;
    int quality = 1;
    SurfaceTexture surface;

    // red
    volatile Socket socket;
    volatile DataOutputStream out;
    final Object sendLock = new Object();
    volatile boolean connected = false;
    volatile boolean streaming = true;
    boolean tracking = false, recording = false;

    // envio de cuadros (siempre el mas reciente, se descartan los atrasados)
    final Object frameLock = new Object();
    byte[] workBuf;
    int pendingW = 0, pendingH = 0;
    volatile boolean alive = true;

    // descubrimiento
    WifiManager.MulticastLock mcLock;
    volatile DatagramSocket discoverySock;
    final Map<String, String> foundPcs = new LinkedHashMap<>();

    // ------------------------------------------------------------------ ciclo de vida
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getSharedPreferences("camarapro", MODE_PRIVATE);
        quality = prefs.getInt("quality", 1);
        buildUi();
        Thread sender = new Thread(this::senderLoop, "sender");
        sender.start();
        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) {
            startCamera();
        } else {
            toast("Sin permiso de camara: solo funcionara como control remoto");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        startCamera();
        if (!connected) startDiscovery();
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopCamera();
        stopDiscovery();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        alive = false;
        synchronized (frameLock) { frameLock.notifyAll(); }
        disconnect(null);
    }

    // ------------------------------------------------------------------ interfaz
    int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    GradientDrawable round(int color) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(10));
        return g;
    }

    Button btn(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(15);
        b.setBackground(round(0xCC2A2F39));
        b.setPadding(dp(14), dp(6), dp(14), dp(6));
        b.setMinWidth(dp(56));
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(48));
        lp.setMargins(dp(4), dp(4), dp(4), dp(4));
        b.setLayoutParams(lp);
        return b;
    }

    TextView label(String text, int size, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(size);
        t.setTextColor(color);
        return t;
    }

    void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        preview = new TextureView(this);
        preview.setSurfaceTextureListener(this);
        root.addView(preview, new FrameLayout.LayoutParams(-1, -1));

        // barra superior
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setPadding(dp(12), dp(8), dp(12), dp(8));
        top.setGravity(Gravity.CENTER_VERTICAL);
        statusText = label("Buscando PC...", 14, Color.WHITE);
        statusText.setBackground(round(0x99000000));
        statusText.setPadding(dp(10), dp(4), dp(10), dp(4));
        top.addView(statusText);
        recText = label("", 15, 0xFFFF5555);
        recText.setTypeface(Typeface.DEFAULT_BOLD);
        recText.setPadding(dp(14), 0, 0, 0);
        top.addView(recText);
        root.addView(top, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        // panel de conexion
        connectPanel = new LinearLayout(this);
        connectPanel.setOrientation(LinearLayout.VERTICAL);
        connectPanel.setBackground(round(0xE61F232B));
        connectPanel.setPadding(dp(20), dp(16), dp(20), dp(16));
        TextView t = label("Conectar a la PC", 20, Color.WHITE);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        connectPanel.addView(t);
        connectPanel.addView(label("Abre CamaraPro en la PC (misma red WiFi). Aparecera aqui:", 13, 0xFFB0B5BD));
        pcList = new LinearLayout(this);
        pcList.setOrientation(LinearLayout.VERTICAL);
        connectPanel.addView(pcList);
        connectPanel.addView(label("O escribe la IP que muestra la PC:", 13, 0xFFB0B5BD));
        LinearLayout ipRow = new LinearLayout(this);
        ipInput = new EditText(this);
        ipInput.setHint("192.168.1.10");
        ipInput.setText(prefs.getString("ip", ""));
        ipInput.setTextColor(Color.WHITE);
        ipInput.setHintTextColor(0xFF777777);
        ipInput.setSingleLine(true);
        ipRow.addView(ipInput, new LinearLayout.LayoutParams(dp(200), -2));
        ipRow.addView(btn("Conectar", v -> connect(ipInput.getText().toString().trim())));
        connectPanel.addView(ipRow);
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(dp(420), -2, Gravity.CENTER);
        root.addView(connectPanel, cp);

        // panel de control (abajo)
        controlPanel = new LinearLayout(this);
        controlPanel.setOrientation(LinearLayout.VERTICAL);
        controlPanel.setVisibility(View.GONE);

        HorizontalScrollView sceneScroll = new HorizontalScrollView(this);
        sceneRow = new LinearLayout(this);
        sceneScroll.addView(sceneRow);
        controlPanel.addView(sceneScroll);

        HorizontalScrollView sc = new HorizontalScrollView(this);
        LinearLayout row = new LinearLayout(this);
        recBtn = btn("● Grabar", v -> sendCmd("{\"cmd\":\"record\"}"));
        recBtn.setBackground(round(0xDDE5484D));
        row.addView(recBtn);
        trackBtn = btn("Seguimiento: NO", v -> sendCmd("{\"cmd\":\"track\",\"on\":" + (!tracking) + "}"));
        row.addView(trackBtn);
        row.addView(btn("Zoom +", v -> sendCmd("{\"cmd\":\"zoom_step\",\"value\":0.25}")));
        row.addView(btn("Zoom −", v -> sendCmd("{\"cmd\":\"zoom_step\",\"value\":-0.25}")));
        row.addView(btn("◀", v -> sendCmd("{\"cmd\":\"pan\",\"dx\":-0.05}")));
        row.addView(btn("▲", v -> sendCmd("{\"cmd\":\"pan\",\"dy\":-0.05}")));
        row.addView(btn("▼", v -> sendCmd("{\"cmd\":\"pan\",\"dy\":0.05}")));
        row.addView(btn("▶", v -> sendCmd("{\"cmd\":\"pan\",\"dx\":0.05}")));
        row.addView(btn("Centrar", v -> sendCmd("{\"cmd\":\"reset\"}")));
        row.addView(btn("Foto", v -> sendCmd("{\"cmd\":\"snapshot\"}")));
        row.addView(btn("Cambiar camara", v -> switchCamera()));
        qualityBtn = btn("Calidad: " + QUALITY_NAMES[quality], v -> cycleQuality());
        row.addView(qualityBtn);
        videoBtn = btn("Video: SI", v -> {
            streaming = !streaming;
            videoBtn.setText(streaming ? "Video: SI" : "Video: NO");
        });
        row.addView(videoBtn);
        row.addView(btn("Desconectar", v -> disconnect("Desconectado")));
        sc.addView(row);
        controlPanel.addView(sc);
        controlPanel.setBackgroundColor(0x88000000);
        root.addView(controlPanel, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

        setContentView(root);
    }

    void toast(String s) {
        ui.post(() -> Toast.makeText(this, s, Toast.LENGTH_SHORT).show());
    }

    // ------------------------------------------------------------------ camara
    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
        surface = st;
        startCamera();
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) { }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
        stopCamera();
        surface = null;
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture st) { }

    int findCamera(int facing) {
        Camera.CameraInfo info = new Camera.CameraInfo();
        for (int i = 0; i < Camera.getNumberOfCameras(); i++) {
            Camera.getCameraInfo(i, info);
            if (info.facing == facing) return i;
        }
        return Camera.getNumberOfCameras() > 0 ? 0 : -1;
    }

    Camera.Size chooseSize(List<Camera.Size> sizes, int w, int h) {
        Camera.Size best = sizes.get(0);
        long bestDiff = Long.MAX_VALUE;
        for (Camera.Size s : sizes) {
            long diff = Math.abs((long) s.width * s.height - (long) w * h)
                    + (Math.abs(s.width * 9 - s.height * 16) < 20 ? 0 : 200000);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = s;
            }
        }
        return best;
    }

    void startCamera() {
        if (surface == null || camera != null) return;
        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        int id = findCamera(camFacing);
        if (id < 0) return;
        try {
            camera = Camera.open(id);
            Camera.Parameters p = camera.getParameters();
            Camera.Size s = chooseSize(p.getSupportedPreviewSizes(), SIZES[quality][0], SIZES[quality][1]);
            p.setPreviewSize(s.width, s.height);
            p.setPreviewFormat(ImageFormat.NV21);
            List<String> fm = p.getSupportedFocusModes();
            if (fm != null && fm.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)) {
                p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO);
            }
            camera.setParameters(p);
            camW = s.width;
            camH = s.height;

            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(id, info);
            int deg = 0;
            switch (getWindowManager().getDefaultDisplay().getRotation()) {
                case Surface.ROTATION_90: deg = 90; break;
                case Surface.ROTATION_180: deg = 180; break;
                case Surface.ROTATION_270: deg = 270; break;
            }
            int display;
            if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
                frameRotation = (info.orientation + deg) % 360;
                display = (360 - frameRotation) % 360;
            } else {
                frameRotation = (info.orientation - deg + 360) % 360;
                display = frameRotation;
            }
            camera.setDisplayOrientation(display);
            camera.setPreviewTexture(surface);
            int bufSize = camW * camH * ImageFormat.getBitsPerPixel(ImageFormat.NV21) / 8;
            synchronized (frameLock) {
                workBuf = new byte[bufSize];
                pendingW = 0;
            }
            for (int i = 0; i < 3; i++) camera.addCallbackBuffer(new byte[bufSize]);
            camera.setPreviewCallbackWithBuffer(this);
            camera.startPreview();
            if (connected) sendHello();
        } catch (Exception e) {
            toast("No se pudo abrir la camara: " + e.getMessage());
            stopCamera();
        }
    }

    void stopCamera() {
        if (camera == null) return;
        try {
            camera.setPreviewCallbackWithBuffer(null);
            camera.stopPreview();
            camera.release();
        } catch (Exception ignored) { }
        camera = null;
    }

    void switchCamera() {
        camFacing = camFacing == Camera.CameraInfo.CAMERA_FACING_BACK
                ? Camera.CameraInfo.CAMERA_FACING_FRONT : Camera.CameraInfo.CAMERA_FACING_BACK;
        stopCamera();
        startCamera();
    }

    void cycleQuality() {
        quality = (quality + 1) % SIZES.length;
        prefs.edit().putInt("quality", quality).apply();
        qualityBtn.setText("Calidad: " + QUALITY_NAMES[quality]);
        stopCamera();
        startCamera();
    }

    @Override
    public void onPreviewFrame(byte[] data, Camera cam) {
        if (connected && streaming) {
            synchronized (frameLock) {
                if (pendingW == 0 && workBuf != null && workBuf.length == data.length) {
                    System.arraycopy(data, 0, workBuf, 0, data.length);
                    pendingW = camW;
                    pendingH = camH;
                    frameLock.notifyAll();
                }
            }
        }
        cam.addCallbackBuffer(data);
    }

    void senderLoop() {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(200_000);
        while (alive) {
            byte[] nv;
            int w, h;
            synchronized (frameLock) {
                while (alive && pendingW == 0) {
                    try { frameLock.wait(); } catch (InterruptedException e) { return; }
                }
                if (!alive) return;
                // pendingW sigue != 0 mientras comprimimos: la camara no toca este buffer
                nv = workBuf;
                w = pendingW;
                h = pendingH;
            }
            byte[] jpeg = null;
            bos.reset();
            try {
                YuvImage yuv = new YuvImage(nv, ImageFormat.NV21, w, h, null);
                yuv.compressToJpeg(new Rect(0, 0, w, h), JPEG_Q[quality], bos);
                jpeg = bos.toByteArray();
            } catch (Exception ignored) { }
            synchronized (frameLock) { pendingW = 0; }
            if (jpeg != null) sendPacket('F', jpeg);
        }
    }

    // ------------------------------------------------------------------ red
    void sendPacket(char type, byte[] data) {
        synchronized (sendLock) {
            DataOutputStream o = out;
            if (o == null) return;
            try {
                o.writeByte(type);
                o.writeInt(data.length);
                o.write(data);
                o.flush();
            } catch (IOException e) {
                disconnect("Se perdio la conexion");
            }
        }
    }

    void sendCmd(String json) {
        if (!connected) return;
        new Thread(() -> sendPacket('C', json.getBytes(StandardCharsets.UTF_8))).start();
    }

    void sendHello() {
        try {
            JSONObject h = new JSONObject();
            h.put("name", Build.MODEL);
            h.put("rotate", frameRotation);
            byte[] data = h.toString().getBytes(StandardCharsets.UTF_8);
            new Thread(() -> sendPacket('H', data)).start();
        } catch (Exception ignored) { }
    }

    void connect(String ip) {
        if (ip.isEmpty()) {
            toast("Escribe la IP de la PC");
            return;
        }
        statusText.setText("Conectando a " + ip + "...");
        new Thread(() -> {
            try {
                Socket s = new Socket();
                s.connect(new InetSocketAddress(ip, TCP_PORT), 4000);
                s.setTcpNoDelay(true);
                socket = s;
                out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 1 << 16));
                connected = true;
                prefs.edit().putString("ip", ip).apply();
                sendHello();
                stopDiscovery();
                ui.post(() -> {
                    statusText.setText("Conectado a " + ip);
                    connectPanel.setVisibility(View.GONE);
                    controlPanel.setVisibility(View.VISIBLE);
                });
                readerLoop(s);
            } catch (IOException e) {
                ui.post(() -> statusText.setText("No se pudo conectar a " + ip));
                toast("No se pudo conectar. Revisa que la PC y el celular esten en la misma red WiFi.");
            }
        }).start();
    }

    void readerLoop(Socket s) {
        try {
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
            while (connected) {
                char type = (char) in.readUnsignedByte();
                int len = in.readInt();
                if (len < 0 || len > 1_000_000) break;
                byte[] data = new byte[len];
                in.readFully(data);
                if (type == 'S') {
                    JSONObject st = new JSONObject(new String(data, StandardCharsets.UTF_8));
                    ui.post(() -> applyStatus(st));
                }
            }
        } catch (Exception ignored) { }
        disconnect("Se perdio la conexion");
    }

    void applyStatus(JSONObject st) {
        try {
            recording = st.optBoolean("recording");
            tracking = st.optBoolean("tracking");
            int secs = st.optInt("rec_seconds");
            recText.setText(recording ? String.format("● REC %02d:%02d", secs / 60, secs % 60) : "");
            recBtn.setText(recording ? "■ Detener" : "● Grabar");
            String face = st.optBoolean("face") ? " (rostro ✓)" : "";
            trackBtn.setText(tracking ? "Seguimiento: SI" + face : "Seguimiento: NO");
            trackBtn.setBackground(round(tracking ? 0xDD3D8BFD : 0xCC2A2F39));

            JSONArray arr = st.optJSONArray("scenes");
            int active = st.optInt("scene");
            List<String> names = new ArrayList<>();
            if (arr != null) for (int i = 0; i < arr.length(); i++) names.add(arr.getString(i));
            if (!names.equals(lastScenes) || active != lastActiveScene) {
                lastScenes = names;
                lastActiveScene = active;
                sceneRow.removeAllViews();
                for (int i = 0; i < names.size(); i++) {
                    final int idx = i;
                    Button b = btn(names.get(i), v -> sendCmd("{\"cmd\":\"scene\",\"index\":" + idx + "}"));
                    b.setBackground(round(i == active ? 0xDD3D8BFD : 0xCC2A2F39));
                    sceneRow.addView(b);
                }
            }
        } catch (Exception ignored) { }
    }

    void disconnect(String msg) {
        boolean was = connected;
        connected = false;
        synchronized (sendLock) { out = null; }
        Socket s = socket;
        socket = null;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
        if (was && msg != null) {
            ui.post(() -> {
                statusText.setText(msg);
                controlPanel.setVisibility(View.GONE);
                connectPanel.setVisibility(View.VISIBLE);
                recText.setText("");
                lastScenes = new ArrayList<>();
                startDiscovery();
            });
        }
    }

    // ------------------------------------------------------------------ descubrimiento
    void startDiscovery() {
        if (discoverySock != null) return;
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wm != null && mcLock == null) {
                mcLock = wm.createMulticastLock("camarapro");
                mcLock.setReferenceCounted(false);
            }
            if (mcLock != null) mcLock.acquire();
        } catch (Exception ignored) { }
        new Thread(() -> {
            try {
                DatagramSocket ds = new DatagramSocket(null);
                ds.setReuseAddress(true);
                ds.setBroadcast(true);
                ds.bind(new InetSocketAddress(UDP_PORT));
                ds.setSoTimeout(1000);
                discoverySock = ds;
                byte[] buf = new byte[2048];
                while (discoverySock == ds) {
                    try {
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        ds.receive(p);
                        String msg = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                        if (!msg.startsWith(MAGIC)) continue;
                        JSONObject j = new JSONObject(msg.substring(MAGIC.length()));
                        String ip = p.getAddress().getHostAddress();
                        String name = j.optString("name", ip);
                        synchronized (foundPcs) {
                            if (!foundPcs.containsKey(ip)) {
                                foundPcs.put(ip, name);
                                ui.post(this::refreshPcList);
                            }
                        }
                    } catch (java.net.SocketTimeoutException ignored) {
                    } catch (Exception e) {
                        if (discoverySock != ds) break;
                    }
                }
                ds.close();
            } catch (Exception e) {
                ui.post(() -> statusText.setText("Busqueda automatica no disponible; usa la IP"));
            }
        }).start();
        statusText.setText("Buscando PC...");
    }

    void stopDiscovery() {
        DatagramSocket ds = discoverySock;
        discoverySock = null;
        if (ds != null) ds.close();
        try { if (mcLock != null && mcLock.isHeld()) mcLock.release(); } catch (Exception ignored) { }
    }

    void refreshPcList() {
        pcList.removeAllViews();
        synchronized (foundPcs) {
            for (Map.Entry<String, String> e : foundPcs.entrySet()) {
                String ip = e.getKey();
                Button b = btn("💻 " + e.getValue() + "  (" + ip + ")", v -> connect(ip));
                b.setBackground(round(0xDD3D8BFD));
                pcList.addView(b);
            }
        }
        if (!connected) statusText.setText("PC encontrada: toca para conectar");
    }
}
