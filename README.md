# AudioLink

Transmite el audio de tu PC (Windows) al celular Android por WiFi con el menor delay posible.

- **PC** (`pc/`): captura lo que suena en Windows (WASAPI loopback) y lo manda por UDP en PCM sin comprimir (sin códec = sin delay de codificación).
- **Android** (`android/`): recibe y reproduce con AudioTrack en modo baja latencia, con servicio en primer plano (sigue sonando con la pantalla apagada).

## Uso
1. Abrí `AudioLinkPC.exe` en la PC (permití el firewall en redes privadas la primera vez).
2. Abrí AudioLink en el celular, tocá **Buscar PC** (o escribí la IP que muestra la app de PC), elegí calidad y latencia y tocá **Conectar**.

## Consejos para el menor delay
- Usá WiFi de 5 GHz o, mejor, el hotspot del celular / USB tethering.
- Calidad **Máxima (48 kHz)**: coincide con la frecuencia nativa del celular y activa la ruta de audio rápida.
- Latencia **Mínima** si tu WiFi es estable; si se corta, subí a **Baja** o **Estable**.
- Si usás auriculares Bluetooth en el celular, ellos suman 100-200 ms por su cuenta: usá cable.

## Compilar
Subí esta carpeta a un repo de GitHub: Actions compila el APK y el EXE (pestaña Actions → artefactos). Con un tag `v1.0` también los publica en Releases.
