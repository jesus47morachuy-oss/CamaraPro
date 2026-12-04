# CamaraPro — control de cámaras tipo OBS + celular por WiFi

**PC (CamaraPro.exe)**
- Escenas: una cámara, imagen en imagen o lado a lado (agrega más con "+").
- Fuentes: cámaras/webcams de la PC y la cámara del celular por WiFi.
- Seguimiento automático de rostro: zoom y paneo digital suaves que siguen a la persona.
- Zoom y paneo manual, texto en pantalla, fotos y grabación MP4 (en `Videos\CamaraPro`).

**Celular (CamaraProRemoto.apk)**
- Encuentra la PC solo (misma red WiFi) o por IP.
- Envía su cámara a la PC (frontal/trasera, calidad baja/media/alta).
- Control remoto: cambiar escena, grabar, seguimiento, zoom, mover encuadre, foto.

## Cómo obtener el .exe y el .apk (sin instalar nada)
1. Crea una cuenta en github.com y un repositorio nuevo (puede ser privado).
2. Sube TODO el contenido de esta carpeta (botón "Add file → Upload files";
   arrastra las carpetas `pc`, `android` y `.github`).
3. Entra a la pestaña **Actions** → "Compilar CamaraPro". Espera ~5 min a que salga ✅.
4. Abajo, en **Artifacts**, descarga `CamaraPro-Windows` (el .exe) y `CamaraPro-Android` (el .apk).

Alternativa local: con Python instalado en Windows, doble clic a `pc\compilar_exe.bat`.
El APK también se puede compilar abriendo la carpeta `android` en Android Studio.

## Uso
1. Abre `CamaraPro.exe`. La primera vez Windows pregunta por el firewall:
   marca **Redes privadas** y acepta (sin esto el celular no conecta).
2. Instala el APK en el celular (permite "instalar apps de origen desconocido").
3. Con ambos en la misma red WiFi, abre la app: toca tu PC en la lista o escribe la IP
   que aparece arriba a la derecha en CamaraPro.
4. Si la imagen del celular sale girada, selecciónala en "Fuentes" y usa "Rotar 90°".

Puertos usados: TCP 47800 (video y control) y UDP 47801 (búsqueda automática).
