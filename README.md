# FoldLink

**Use your Android phone seamlessly from your Googlebook laptop, Chromebook, Android desktop, or tablet — apps in resizable windows, screen mirroring, Samsung DeX / Desktop Mode, live audio, synced clipboard, and call control over Wi-Fi or USB-C.**

[![Download APK](https://img.shields.io/github/v/release/ivanrg1981/FoldLink?label=Download%20APK&color=22C55E&logo=github)](https://github.com/ivanrg1981/FoldLink/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/ivanrg1981/FoldLink/total?color=0EA5E9&label=Downloads)](https://github.com/ivanrg1981/FoldLink/releases/latest)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
[![Support on Ko-fi](https://img.shields.io/badge/Support%20on-Ko--fi-FF5E5B?logo=ko-fi&logoColor=white)](https://ko-fi.com/ivan_1981)
![Android](https://img.shields.io/badge/Android-11%2B%20(Wireless%20ADB)-3DDC84?logo=android&logoColor=white)
![Languages](https://img.shields.io/badge/Languages-11%20Supported-0EA5E9)

🇬🇧 **English** · 🇪🇸 **[Español (Manual de Usuario ↓)](#es-manual)**

---

## 📸 Screenshots
<img width="2880" height="1800" alt="FoldLink_App" src="https://github.com/user-attachments/assets/93a5adc7-0c6e-4a87-baf2-6bd4fb5a27e8" />
<img width="2880" height="1800" alt="FoldLink_multiple_apps" src="https://github.com/user-attachments/assets/d41346c1-a39b-492a-b2db-33b2eeb0ebfc" />
<img width="2880" height="1800" alt="FoldLink_Dex" src="https://github.com/user-attachments/assets/862dfe34-983d-4cd7-b716-b336e3e3c359" />


## ✨ What FoldLink Does

FoldLink turns any Android desktop, Chromebook, or tablet into a fast, low-latency workspace for **any Android phone** (Samsung Galaxy, Google Pixel, Xiaomi, OnePlus, Motorola, foldables, and more) — **100% free and ad-free**, powered by `scrcpy` over Direct LAN TCP or USB-C.

- **🪟 Multi-Window App Streaming**: Open up to 5 individual phone apps simultaneously in independent, resizable windows. Apps open in your phone's natural aspect ratio and resize dynamically in real time when you drag any border or maximize — no black bars, no session restarts.
- **🖥️ Samsung DeX & Android Desktop Mode**: Launch a full desktop session with taskbar, wallpaper, app drawer, and true resizable floating windows (plus a 1-click Cascade button and resolution presets: 1080p, 1200p, 1440p, or Fit to window).
- **📱 Physical Screen Mirroring**: Mirror your phone's active screen with hardware volume/power keys and automatic foldable posture support.
- **🔊 Persistent Phone Audio & Media Controls**: Stream phone music, podcasts, and app audio continuously to your host speakers or Bluetooth headphones, with Play/Pause/Prev/Next controls built in.
- **📋 Bidirectional Synced Clipboard**: Copy on your laptop and paste on your phone (or vice versa) automatically, with a 25-item history panel.
- **📞 Live Call Control** *(with optional Companion)*: See incoming calls on screen and Answer, Decline, Hang up, or toggle Phone Speaker without picking up your phone.
- **🖤 Pure-Black OLED Always-On Display (AOD)** *(with optional Companion)*: Keeps your phone awake for virtual displays on a minimal, ultra-low-brightness OLED clock screen with burn-in protection. Double-tap your phone anytime to exit.
- **🌍 11 Languages + Auto-Detection**: Automatically detects your system language (`English`, `Español`, `Português`, `Français`, `Deutsch`, `Italiano`, `中文 简体`, `日本語`, `한국어`, `العربية` with RTL, `हिन्दी`) with instant live switching in Settings.

---

## 📦 Which APK Should I Install?

Download the latest APKs from **[Releases](../../releases/latest)**. FoldLink includes **two apps** — only the first one is required:

| APK | Install On | Required? | Purpose |
| :--- | :--- | :---: | :--- |
| **`FoldLink-v5.0.1-release.apk`** | **Your laptop / desktop / tablet / Chromebook** (the device where you want to *see and control* your phone) | **Required** | Main FoldLink app: app drawer, resizable app windows, mirroring, DeX / Desktop mode, audio, synced clipboard |
| **`FoldLink-Companion-v5.0.0.apk`** | **Your Android phone** | Optional *(recommended)* | High-res native app icons, Answer/Hang-up/Speaker call controls, Mobile Handoff (auto-closes host window if you open the app on your phone), and black OLED AOD screen |

> **Note:** FoldLink works great with **only** the main app installed on your host device. Installing **FoldLink Companion** on your phone simply unlocks the extra polish features above.

---

## 🚀 Quick Start Guide (2 Minutes)

### Step 1 — Enable Wireless Debugging on Your Android Phone (One-Time Setup)
1. Open **Settings → About phone → Software information** (on Pixel / stock Android: **Settings → About phone**).
2. Tap **Build number** 7 times until you see *"You are now a developer!"*.
3. Go back to **Settings → Developer options** (or **System → Developer options**).
4. Enable **Wireless debugging** (make sure both devices are on the **same Wi-Fi network**).
   - *(Optional)* Enable **USB debugging** as well if you also want USB-C cable support.

### Step 2 — Pair Your Phone in FoldLink (One-Time Setup)
1. Open **FoldLink** on your laptop/tablet.
2. On your phone, tap **Wireless debugging → Pair device with pairing code**.
3. In FoldLink, expand **Pair Wi-Fi (6-digit code)** — FoldLink usually detects your phone's IP and pairing port automatically.
4. Enter the **6-digit code** shown on your phone and tap **Pair phone**.
5. Once paired, tap **Connect** next to your phone under **Available devices**.

> **Tip (USB-C users):** Plug in a USB-C cable with USB Debugging enabled, accept the prompt on your phone, and tap **Connect**. You can even tap **Switch to Wi-Fi** inside FoldLink's options menu to unplug the cable afterwards!

### Step 3 — (Optional) Set Up FoldLink Companion on Your Phone
1. Install **`FoldLink-Companion-v5.0.0.apk`** on your Android phone and open it once.
2. Grant the two optional permissions if you want those features:
   - **Call control**: answer, decline, hang up, or toggle phone speaker from your host screen.
   - **Usage access**: enables *Mobile Handoff* (if you open a cast app directly on your phone, its host window closes automatically).
3. FoldLink detects and connects to Companion automatically over local Wi-Fi.

---

## 🎛️ Daily Usage & Shortcuts

### App Windows & Live Resizing
- **Click any app** to launch it in its own window.
- **Drag any window border or maximize** to resize smoothly in real time without black bars or session restarts.
- **Long-press any app icon** to choose **Fit to window**, **Portrait (Phone)**, or **Fold / Tablet 4:3**, toggle **Favorites**, or **Pin a desktop shortcut**.

### Samsung DeX / Android Desktop Mode
- Click **DeX** (on Samsung phones) or **Desktop** (on other Android phones) in the bottom bar.
- **Unlock your phone** when prompted so Android / One UI loads the wallpaper, taskbar, clock, and Apps menu properly.
- Use the **Windows** toggle in the top bar for resizable floating windows, or tap the **Cascade** button (`⧉`) to instantly organize open fullscreen apps into floating desktop windows.

### Keyboard & Mouse Shortcuts
- **Left Click / Drag / Scroll wheel / Touchpad two-finger scroll**: native touch & smooth scrolling
- **Right Click** or **`Esc`**: Android **Back**
- **`Ctrl + C` / `Ctrl + X` / `Ctrl + V`**: bidirectional copy, cut, and paste between host and phone
- **Physical keyboard**: type directly (phone on-screen keyboard hides automatically)

---

## ❓ Troubleshooting & FAQ

- **Why do banking apps, Netflix, or password managers show a black screen?**
  Android's `FLAG_SECURE` security flag intentionally blocks screen capture on DRM or sensitive screens.
- **My phone doesn't appear under Available devices.**
  Verify both devices are on the **same Wi-Fi network** (not guest Wi-Fi with client isolation), toggle **Wireless debugging** OFF/ON on your phone, and tap **Refresh (↻)** in FoldLink — or use **Connect manually by IP:Port** with the address shown in Wireless Debugging.
- **Samsung DeX opened without a taskbar or wallpaper.**
  Make sure your phone is **unlocked** when starting DeX and that **Settings → Display → Taskbar** is enabled on your Samsung phone.
- **Does FoldLink require root or a PC?**
  No root and no terminal/PC required — everything pairs directly inside the app.
- **Android / Google Play Protect shows a warning when installing the APK. Is it safe?**
  Yes. Because FoldLink is distributed directly on GitHub instead of Google Play, Android asks you to allow installing unknown apps and Play Protect may show an unrecognized-app warning. You can verify the official APKs against the **SHA-256 checksums** listed in every GitHub Release.
- **How do I access diagnostic logs for a bug report?**
  Open **Settings (⚙)** and tap the **`FoldLink v5.x.x`** header **5 times** to reveal hidden diagnostic tools.

---

## 🛠️ Building from Source & License

FoldLink is open source under the **[GNU General Public License v3.0](LICENSE)**.

- **Modules**: `:app` (main FoldLink host app, v5.0.1), `:companion` (optional phone Companion app, v5.0.0), plus helper agent/bridge sources in `agent/` and `bridge-src/`.
- **Requirements**: JDK 17, Android SDK 35, and Gradle (or open directly in Android Studio).
- **Build APKs** (automatically uses debug signing unless you provide your own `keystore.properties` or `FOLDLINK_KEYSTORE_*` environment variables):
  ```bash
  gradle :app:assembleRelease :companion:assembleRelease
  ```
- **Third-party open-source projects used**: [`scrcpy`](https://github.com/Genymobile/scrcpy) (Apache-2.0) and [`libadb-android`](https://github.com/MuntashirAkon/libadb-android).

---

## ☕ Support FoldLink

FoldLink is free and ad-free. If you enjoy using it, you can support ongoing development on Ko-fi:

👉 **[ko-fi.com/ivan_1981](https://ko-fi.com/ivan_1981)**

---
---

<a id="es-manual"></a>

# 🇪🇸 FoldLink — Manual de Usuario (Español)

**Usa tu teléfono Android desde tu portátil, tablet, Chromebook o equipo con Android de escritorio: apps en ventanas redimensionables, duplicación de pantalla, Samsung DeX / Modo Escritorio, audio en directo, portapapeles sincronizado y control de llamadas por Wi-Fi o USB-C.**

---

## ✨ ¿Qué puedes hacer con FoldLink?

FoldLink convierte tu portátil, tablet o equipo Android en un espacio de trabajo fluido y de ultra baja latencia para **cualquier teléfono Android** (Samsung Galaxy, Google Pixel, Xiaomi, OnePlus, Motorola, plegables y más), **100% gratis y sin anuncios**, usando `scrcpy` sobre conexión directa LAN TCP o cable USB-C.

- **🪟 Apps en ventanas independientes y redimensionables**: Abre hasta 5 apps del móvil a la vez, cada una en su propia ventana. Se abren en el formato natural de tu teléfono y se redimensionan de forma fluida en tiempo real cuando estiras o maximizas la ventana, sin franjas negras ni reinicios.
- **🖥️ Samsung DeX y Modo Escritorio**: Lanza el escritorio completo con barra de tareas, fondo de pantalla, cajón de aplicaciones y ventanas flotantes redimensionables (con botón de organizar en cascada y perfiles de resolución 1080p, 1200p, 1440p o Ajustar a ventana).
- **📱 Duplicar pantalla física**: Refleja exactamente la pantalla activa del móvil con controles de volumen, encendido y cambio automático al plegar/desplegar teléfonos Fold.
- **🔊 Audio continuo del móvil y controles multimedia**: Escucha música, podcasts, vídeos o notas de voz del móvil en los altavoces o auriculares Bluetooth del equipo, con controles de Reproducir/Pausar/Anterior/Siguiente siempre a mano.
- **📋 Portapapeles bidireccional automático**: Copia en tu equipo y pega directamente en el móvil (y al revés), con historial de los últimos 25 elementos.
- **📞 Control de llamadas en directo** *(con Companion opcional)*: Recibe el aviso de llamada entrante en pantalla y contesta, rechaza, cuelga o activa el altavoz del móvil sin tocar el teléfono.
- **🖤 Pantalla AOD negra OLED** *(con Companion opcional)*: Mantiene el móvil despierto para las ventanas virtuales mostrando solo un reloj sobre fondo negro puro OLED con brillo mínimo y protección anti-quemado. Haz doble toque en el móvil en cualquier momento para salir.
- **🌍 11 idiomas con detección automática**: Detecta el idioma del sistema automáticamente (`English`, `Español`, `Português`, `Français`, `Deutsch`, `Italiano`, `中文 简体`, `日本語`, `한국어`, `العربية` con soporte RTL e `हिन्दी`) y permite cambiarlo al instante en Ajustes.

---

## 📦 ¿Qué archivo APK debo instalar en cada dispositivo?

Descarga las últimas APKs en **[Releases](../../releases/latest)**. FoldLink incluye **dos aplicaciones** — solo la primera es obligatoria:

| Archivo APK | Dónde instalarlo | ¿Obligatorio? | Para qué sirve |
| :--- | :--- | :---: | :--- |
| **`FoldLink-v5.0.1-release.apk`** | **En tu ordenador / tablet / Chromebook** (el equipo desde el que quieres *ver y controlar* tu móvil) | **Sí** | App principal: cajón de apps, ventanas redimensionables, duplicación, DeX / Escritorio, audio y portapapeles |
| **`FoldLink-Companion-v5.0.0.apk`** | **En tu teléfono Android** | Opcional *(recomendado)* | Iconos originales de apps en alta calidad, control de llamadas (contestar/colgar/altavoz), relevo automático con el móvil y pantalla negra OLED AOD |

> **Nota:** FoldLink funciona perfectamente instalando **solo** la app principal en el equipo receptor. Instalar **FoldLink Companion** en el móvil añade los extras de comodidad indicados arriba.

---

## 🚀 Guía rápida de instalación y conexión (2 minutos)

### Paso 1 — Activa la Depuración inalámbrica en tu teléfono (solo la primera vez)
1. En tu móvil Android ve a **Ajustes → Acerca del teléfono → Información de software** (en Pixel / Android puro: **Ajustes → Información del teléfono**).
2. Pulsa **7 veces** sobre **Número de compilación** hasta ver el mensaje *«Ya eres desarrollador»*.
3. Vuelve a **Ajustes → Opciones de desarrollador** (o **Sistema → Opciones de desarrollador**).
4. Activa **Depuración inalámbrica** (asegúrate de que ambos dispositivos están en la **misma red Wi-Fi**).
   - *(Opcional)* Activa también **Depuración USB** si quieres poder conectar por cable USB-C.

### Paso 2 — Empareja tu móvil en FoldLink (solo la primera vez)
1. Abre **FoldLink** en tu ordenador/tablet.
2. En tu teléfono, entra en **Depuración inalámbrica → Emparejar dispositivo con código de emparejamiento**.
3. En FoldLink, despliega **Emparejar Wi-Fi (código 6 dígitos)** — normalmente la IP y el puerto se detectan solos.
4. Introduce el **código de 6 dígitos** que muestra tu móvil y pulsa **Emparejar teléfono**.
5. Cuando aparezca tu móvil bajo **Dispositivos disponibles**, pulsa **Conectar**.

> **Consejo (cable USB-C):** También puedes conectar el móvil por cable USB-C (con Depuración USB activa), aceptar el aviso en el móvil y pulsar **Conectar**. Después puedes pulsar **Pasar a Wi-Fi** en el menú de opciones de FoldLink y quitar el cable.

### Paso 3 — (Opcional) Configura FoldLink Companion en tu teléfono
1. Instala **`FoldLink-Companion-v5.0.0.apk`** en tu teléfono Android y ábrela una vez.
2. Concede los dos permisos opcionales si quieres usar esas funciones:
   - **Control de llamadas**: muestra llamadas entrantes y permite contestar, colgar o activar el altavoz.
   - **Acceso de uso (Relevo con el móvil)**: si abres en el teléfono una app que tenías proyectada en el ordenador, la ventana se cierra automáticamente en el ordenador.
3. FoldLink se conectará con Companion automáticamente por Wi-Fi local.

---

## 🎛️ Uso diario y atajos

### Ventanas de apps y redimensionado fluido
- **Un clic** en cualquier app la abre en su propia ventana independiente.
- **Arrastra cualquier borde o maximiza** para redimensionar en tiempo real sin franjas negras ni reinicios.
- **Mantén pulsado (clic largo)** sobre cualquier app para abrirla en **Adaptado a ventana**, **Vertical (Teléfono)** o **Fold / Tablet 4:3**, marcarla como **Favorita** o **Anclar un acceso directo**.

### Samsung DeX y Modo Escritorio
- Pulsa **DeX** (en Samsung) o **Escritorio** (en otros Android) en la barra inferior.
- **Desbloquea tu teléfono** cuando te lo pida para que Android / One UI cargue correctamente el fondo de pantalla, la barra de tareas, el reloj y el menú de apps.
- Usa el botón **Ventanas** en la barra superior para ventanas flotantes redimensionables, o el botón **Cascada** (`⧉`) para convertir y ordenar en cascada las apps que estuvieran a pantalla completa.

### Atajos de teclado y ratón
- **Clic izquierdo / Arrastrar / Rueda del ratón / Scroll con dos dedos**: interacción táctil y desplazamiento fluido.
- **Clic derecho** o **`Esc`**: botón **Atrás** de Android.
- **`Ctrl + C` / `Ctrl + X` / `Ctrl + V`**: copiar, cortar y pegar entre tu equipo y tu móvil.
- **Teclado físico**: escribe directamente (el teclado en pantalla del móvil se oculta automáticamente).

---

## ❓ Preguntas frecuentes y solución de problemas

- **¿Por qué apps de bancos, Netflix o gestores de contraseñas se ven en negro?**
  Es la protección `FLAG_SECURE` de Android, que bloquea la captura de pantallas protegidas o bancarias por seguridad.
- **Mi teléfono no aparece en «Dispositivos disponibles».**
  Comprueba que ambos dispositivos están en la **misma red Wi-Fi** (sin aislamiento de red de invitados), apaga y vuelve a encender **Depuración inalámbrica** en tu móvil y pulsa **Actualizar (↻)** en FoldLink — o usa **Conectar manualmente por IP:Puerto**.
- **Samsung DeX se abrió sin barra de tareas o sin fondo de pantalla.**
  Asegúrate de tener el móvil **desbloqueado** al iniciar DeX y de tener activada **Ajustes → Pantalla → Barra de tareas** en tu Samsung.
- **¿Necesito root o un PC para configurarlo?**
  No. Todo funciona sin root y sin comandos: el emparejamiento se hace directamente desde FoldLink.
- **Android / Google Play Protect muestra un aviso al instalar el APK. ¿Es normal?**
  Sí. Al descargarse directamente desde GitHub y no desde Google Play, Android pide activar *«Instalar aplicaciones desconocidas»* y Play Protect puede avisar de que no reconoce la app. Puedes verificar los APKs oficiales comparando sus **checksums SHA-256** publicados en cada Release de GitHub.
- **¿Cómo obtengo logs de diagnóstico si quiero reportar un fallo?**
  Abre **Ajustes (⚙)** y toca **5 veces seguidas** sobre el título **`FoldLink v5.x.x`** para mostrar las herramientas ocultas de diagnóstico.

---

## ☕ Apoya el proyecto

FoldLink es totalmente gratuito y sin anuncios. Si te resulta útil, puedes apoyar su desarrollo continuo invitando a un café:

👉 **[ko-fi.com/ivan_1981](https://ko-fi.com/ivan_1981)**
