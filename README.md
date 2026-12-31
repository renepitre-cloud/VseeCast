# VseeCast

Stream your PC screen, a video file, or a stream URL to a vSeeBox V6 Plus (or any Android TV box) on your home network, or browse a shared PC folder from the TV and play its videos. No ADB or Developer options needed.

© RPautomation

## How it works

```
 PC: VseeCast Sender ──(1) "play http://PC:8090/live.ts"──▶ TV box: VseeCast app (port 7878)
     ffmpeg → MPEG-TS  ◀──(2) TV pulls the video stream ────  ExoPlayer plays it full screen
```

- The **TV app** shows a ready screen and listens on port **7878** for commands. It also answers on UDP **7879** so the PC can find it.
- The **PC sender** encodes with ffmpeg (H.264 + AAC, on your NVIDIA, Intel or AMD GPU if available, otherwise the CPU) and serves the stream on port **8090**.
- Expect about 0.5–1.5 s of delay. That's fine for videos and presentations, but not for gaming.

## Folders

| Path | What |
|---|---|
| `android/` | Android TV receiver app (Kotlin, Media3 ExoPlayer), package `com.rpautomation.vseecast` |
| `sender/vseecast_sender.py` | Windows sender (Python + tkinter + ffmpeg) |
| `sender/build_sender.bat` | Builds `VseeCastSender.exe` locally with PyInstaller |
| `.github/workflows/build.yml` | GitHub Actions: builds `VseeCast.apk` and `VseeCastSender.exe` and publishes them as a release |

## Build

Push this folder to a GitHub repo (e.g. `renepitre-cloud/VseeCast`, branch `main`). The workflow builds both files and attaches them to a new release. You can also run it by hand from the Actions tab.

The APK is signed with `android/app/vseecast.keystore` (password `vseecast`), so every new build installs over the old one. This key is only for sideloading. Don't reuse it for a Play Store app.

## Install on the vSeeBox

Pick one:

1. **USB stick:** copy `VseeCast.apk` to a USB stick, plug it into the box, open it with the box's file manager, and allow installs from that app when asked.
2. **Download on the box:** in a downloader or browser app on the box, open
   `https://github.com/renepitre-cloud/VseeCast/releases/latest/download/VseeCast.apk`
   (this only works if the repo is **public**).

Then open **VseeCast** from the TV home screen. It shows the box's name and IP address.

## Use

1. Install ffmpeg once on the PC: `winget install Gyan.FFmpeg` (or put `ffmpeg.exe` next to `VseeCastSender.exe`).
2. Open VseeCast on the TV, then run `VseeCastSender.exe` (or `python sender\vseecast_sender.py`).
3. Click **Find boxes** (or type `192.168.2.103`), choose **My screen**, **Video file** or **Stream URL**, then click **Start casting**.
4. Press **Stop**, or press **Back** on the TV remote, to end.

The first time, Windows Firewall will ask to allow the sender on private networks. Click **Allow**, or the TV can't pull the stream.

### PC media library (browse from the TV)

1. In VseeCast Sender, under **Media library**, click **Choose folder...** (e.g. `D:\Videos`), then click **Start sharing**. Tick **Share automatically** to have it share every time the sender opens.
2. On the TV, open VseeCast and press **Browse PC library**. The TV finds your PC on its own and remembers it. You can also click **Open library on TV** in the sender.
3. Use the remote: **OK** opens a folder or plays a video, **Back** goes up a folder. During a video, **OK** shows the controls (pause, seek, next/previous), and the rest of the folder plays in order.

Files play directly from the PC without being re-encoded, so seeking is instant and quality is the original. MP4, MKV, MOV, TS, WebM, AVI and common audio files are listed. If a file won't play, its codec isn't supported by the box. Cast it with **Video file** instead, which converts it as it plays.

The library is read-only and only shows media files inside the chosen folder. Anyone on your home network running VseeCast could browse it while sharing is on.

To share without the window (for example from Task Scheduler at login):

```
python vseecast_sender.py --library "D:\Videos"
```

### PC sound with screen mirroring

Pick an audio device in **Sound**. To send what the PC is playing, enable **Stereo Mix** (Control Panel → Sound → Recording → right-click → Show disabled devices) or install a virtual audio cable (e.g. VB-CABLE) and pick it.

## Watch and control the vSeeBox from a phone, Firestick or PC

1. On the box, open **VseeCast**, choose **Share this screen**, then **Start sharing**. Accept Android's prompts. The screen shows a PIN and an address.
2. On a **phone or Firestick**, install the same `VseeCast.apk`, choose **Watch my vSeeBox** and enter the PIN once. On a **PC**, open `http://<box-ip>:7890` in Chrome or Edge.
3. For the remote buttons, turn on **VseeCast remote control** under Accessibility on the box (**Sharing options > Set up remote control**).

- Firestick remote: arrows, OK, Back and play/pause go to the box. **Hold Back** to leave. **Menu** opens the extra buttons.
- Android asks again after the box restarts, so start sharing again then.
- Apps that block screen capture show a black picture, and apps that block audio capture are silent. That is the app's choice and VseeCast doesn't work around it.
- Sound needs Android 10+, and arrow buttons need Android 13+, on the *shared* device.
- Everything stays on your home network. Don't forward port 7890 on your router: the connection isn't encrypted.

Ports: 7890 (TCP: picture, page and remote) and 7891 (UDP: finding the box).

## Record live TV, with timers

VseeCast Sender on the PC saves what the box shows into a **Recordings** folder inside the shared library, so recordings appear under **Browse PC library**.

1. On the PC, open **VseeCast Sender** and type the PIN shown on the box. Leave the program open.
2. Press **Channels and timers** in the Sender, or in the app's remote panel, or open `http://<box-ip>:7890/#rec`.
3. **Teach a channel** once: type its name, pick the TV app, press **Teach this channel**, go to the channel with the Remote buttons, press **Save**, then **Test**.
4. **Add a timer:** pick the channel, start and stop time, and a date or days to repeat.

At the start time (one minute early) the box reopens the app, repeats the taught presses and the PC starts recording.

- The box must be on and sharing, and the PC on with the Sender open. The Sender keeps the PC from sleeping while there are timers.
- After the box restarts, start sharing again, or timers can't run.
- One recording at a time, and the box shows the recorded channel meanwhile.
- If the TV app changes its layout or channel order, teach that channel again.
- About 2 GB an hour at 720p, 3.7 GB at 1080p.

## ADB debugging

**Share this screen > ADB debugging** shows whether ADB is on and opens Developer options or About. Android doesn't let an app switch ADB on by itself, and some boxes have those pages removed. Turn debugging off when you're finished.

## Control API (for your other apps)

You can drive the TV app from anything on the network:

```
GET http://192.168.2.103:7878/info                 -> status JSON
GET http://192.168.2.103:7878/play?url=<encoded>   -> play any HTTP / HLS / RTSP / TS / MP4 URL
GET http://192.168.2.103:7878/stop
GET http://192.168.2.103:7878/library?url=http://<pc-ip>:8100   -> open a PC library on the TV
```

The PC library (port 8100, discovery on UDP 7880):

```
GET http://<pc-ip>:8100/api/list?path=Movies   -> folders and media files
GET http://<pc-ip>:8100/media/Movies/film.mkv  -> the file (supports seeking)
```

For example, TableCast or OBS could send a stream URL straight to the TV.

## Add apps to the box from your PC, and debug

The box runs a small manage/debug page on port **7882**. Open it in a PC browser
at `http://<box-ip>:7882`, or press **Add apps / Debug box** in VseeCast Sender.
Enter the PIN the box shows (same PIN as sharing).

From that page you can:

- **Add an app** — choose or drop an `.apk`; it uploads to the box, then the box
  shows Android's normal **Install?** prompt. Confirm it on the box with the remote.
- **See the apps on the box** and **Open** or **Uninstall** any of them (uninstall
  also asks you to confirm on the box).
- **Read VseeCast's own log** and the box's model, Android version and IP.

```
GET  http://<box-ip>:7882/                 -> the manage page
GET  http://<box-ip>:7882/api/info         -> device info JSON (no PIN)
GET  http://<box-ip>:7882/api/apps         -> apps on the box (PIN header)
GET  http://<box-ip>:7882/api/log          -> VseeCast log (PIN header)
POST http://<box-ip>:7882/api/install?name=x.apk   -> APK in the body (PIN header)
POST http://<box-ip>:7882/api/open?pkg=...         -> launch an app (PIN header)
POST http://<box-ip>:7882/api/uninstall?pkg=...    -> uninstall prompt (PIN header)
```

All actions send the PIN in an `X-VseeCast-Pin` header. Because the vSeeBox has no
Developer options, VseeCast installs apps the only way a normal app can — through the
system installer, which asks you to confirm each one on the box. It can't silently
push apps or turn on ADB; that needs Developer options, which this firmware hides.

## Troubleshooting

- **"Not open on the TV":** VseeCast has to be on screen. Android 14 doesn't let apps jump to the front by themselves.
- **Library says "No PC library found":** make sure sharing is on, and allow VseeCast Sender (or Python) through Windows Firewall on private networks.
- **No box found:** type the IP address instead. Some routers block broadcasts between Wi-Fi and Ethernet.
- **Choppy video:** lower the size to 1280x720 or reduce Mbps. Use Ethernet on the box if you can.
- **Wrong area captured on a scaled (125%/150%) monitor:** set that monitor to 100% scaling, or pick the other monitor entry.
