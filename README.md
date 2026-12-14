# WE Workshop for Android

Browse, search and download **Wallpaper Engine** Steam Workshop wallpapers directly on your Android phone, and set them as live wallpapers: **video**, **scene** (rendered in real time by a native Rust renderer) and **web** wallpapers, including music‑reactive ones.

[简体中文](#简体中文)

> **Unofficial.** This project is not affiliated with or endorsed by Wallpaper Engine (Kristjan Skutta) or Valve. You need a Steam account that **owns Wallpaper Engine**; the app downloads content the same way the Steam client / SteamCMD does, using your own account.

## Features

- Sign in with your Steam account (password + Steam Guard: mobile app approval, authenticator code or e‑mail code). Only Steam's refresh token is stored, never your password.
- Browse the Workshop: sort (trending, top rated, most subscribed, newest, recently updated), full‑text search (sortable too), and filters for type, tag, **resolution** (portrait phone resolutions first) and content rating.
- **My subscriptions**: lists the wallpapers your Steam account subscribes to (nothing is downloaded automatically). Subscribe or unsubscribe from the detail screen.
- Wallpaper details with preview images; tap any tag to browse it.
- Download queue in the background with progress notification; reorder, move to front, or cancel.
- Files are exported to `Download/WallpaperEngine/<workshop id>/`. The Downloads list tags each item by type (scene / video / web / preset / app) and flags items whose files are missing, with redownload and delete actions.
- **Scan `Download/WallpaperEngine`** (Downloads screen) to add wallpapers that are already there: copied from a PC's `steamapps/workshop/content/431960/<id>`, or downloaded before a reinstall. Needs “All files access”, asked for only when you scan.

### Setting wallpapers

Each downloaded wallpaper offers one button per way it can be used, each with an info dialog explaining the trade‑offs.

- **Scene wallpapers** (`scene.pkg`) are rendered in real time on the GPU by a native renderer (Rust, OpenGL ES, built on [apolline-scene](https://github.com/Pisosenie/apolline-scene)). Shaders, effects, particles, puppet animation, video textures, text layers and scene scripts (camera, animation layers) are supported; parallax follows the phone's tilt, and touch can be passed to scripts as the cursor.
  - Needs Wallpaper Engine's own `assets` folder (shaders, materials), which is not bundled: copy it from your PC's install (Steam app 431960) or pick it with **Import built‑in assets**.
  - Per‑wallpaper framing for phone screens: shift sideways, zoom, keep edge layers on screen, and hide individual layers. Frame rate and tilt strength are adjustable.
  - Effects the renderer can't draw yet are skipped instead of failing the whole scene, and the detail screen lists them. Missing fonts can be mapped to a font file on the phone.
  - Alternatives: render one frame as a static image, or convert the scene to an MP4 loop (experimental).
- **Web wallpapers** run directly in a WebView as a live wallpaper, with the wallpaper's own user properties (changes apply immediately), touch input, and preset support.
  - **Music‑reactive**: the Wallpaper Engine audio spectrum and media‑info APIs (title, artist, cover, progress) are fed from your phone's media playback. Uses Android's playback capture (microphone permission and a one‑off screen‑recording prompt; only media audio is analysed, nothing is recorded) and notification access for media info. Off by default.
  - Alternatives: a static screenshot of the page, or record ~10 s to a video wallpaper.
- **Video wallpapers** play with the built‑in player (“WE Video Wallpaper” also appears in the system live‑wallpaper picker, with its own settings), or the first frame can be set as a static wallpaper.
  - Effects: a black or white status bar shade, blur, saturation, and sharp upscaling for low‑resolution videos.
  - A visual crop editor: drag, pinch to zoom, rotate, mirror and flip, with the frame showing exactly what your screen shows.
- **Render orientation** per wallpaper (scene, video and web): draw on a portrait, landscape or upside‑down canvas, or follow the phone.
- **Per‑wallpaper settings** override the global ones for that wallpaper only.

### Other

- English and Simplified Chinese, light / dark / true black (AMOLED) themes.
- In‑app updates from GitHub Releases (checked on launch at most every 12 h, or manually in Settings).

### Limitations

- The scene renderer is a clean‑room reimplementation: some effects and scripts aren't drawn yet, so a scene can look different from the desktop. Live scenes are also the heaviest option on battery.
- Web wallpapers that rely on Wallpaper Engine's desktop‑only APIs may not work fully; WebGL or slow pages may come out empty as a static screenshot.
- The native renderer ships for `arm64-v8a` and `x86_64` only.
- **Application** wallpapers need the Windows desktop runtime and can't be used on a phone.

## Install

Download the APK from [Releases](../../releases) and install it (Android 10 or later).

If you previously installed a build signed with a different key, uninstall it first.

### Steam “unusual sign in” check

Steam may hold the first sign‑in from a new client and ask a few questions in the Steam mobile app. Answer:

- *Where are you trying to sign in?* → **Steam Client**
- *What are you trying to do?* → **Other**

Don't choose “Vote on a workshop item”, “Collect a free skin” and similar — those are scam patterns and Steam will block the sign‑in.

## How it works

- [JavaSteam](https://github.com/Longi94/JavaSteam) connects to Steam and signs in with Steam's modern auth flow.
- Browsing uses Steam's `PublishedFile.QueryFiles` / `GetDetails` services over the authenticated connection (no Web API key needed).
- Downloads use `javasteam-depotdownloader`: the item's content manifest (`hcontent_file`) is fetched from the Wallpaper Engine workshop depot on Steam's CDN, like DepotDownloader / SteamCMD.
- Scene wallpapers are drawn by `libwe_scene.so` (`native/scene`), a Rust `cdylib` that wraps a vendored copy of apolline-scene (MIT OR Apache‑2.0) in lenient mode, rendering through `glow` on the wallpaper's GLES surface and called from Kotlin over JNI. Scene scripts run in QuickJS (`rquickjs`).
- Web wallpapers load from `file://` in a WebView; a small bridge provides Wallpaper Engine's JavaScript APIs (user properties, audio listener, media integration).

Workarounds for running JavaSteam on Android, in case they help others:

- Android's built‑in `BC` security provider is stripped down (no SHA‑1 `MessageDigest`), and JavaSteam can't register the full BouncyCastle under the same name — the app replaces the platform provider at startup.
- `EWorkshopFileType.from(0)` returns `First` instead of `Community`, so DepotDownloader skips every Wallpaper Engine item as unsupported (and never completes) — the app adds `First` to the supported set.
- `zstd-jni` (AAR) and `xz` must be added explicitly for depot chunk decompression.
- Unified‑message RPCs write to the socket on the calling thread, so they must not be issued from the main thread.

## Build

Requires JDK 21 and the Android SDK (compileSdk 37.2). The scene renderer also needs Rust, [`cargo-ndk`](https://github.com/bbqsrc/cargo-ndk) (`cargo install cargo-ndk`), the Android NDK (27.2.12479018) and libclang (for `rquickjs` bindgen).

Build the native library first; it goes into `app/src/main/jniLibs/` (git‑ignored):

```
./scripts/build-native.sh   # Linux, macOS, or Git Bash on Windows
./gradlew assembleDebug
```

The script finds the NDK through `ANDROID_NDK_HOME`, `ANDROID_HOME`/`ANDROID_SDK_ROOT`, `sdk.dir` in `local.properties`, or the default SDK folder, and adds the Rust Android targets if they are missing. On Linux and macOS libclang is usually found automatically; on Windows set `LIBCLANG_PATH` to a folder with `libclang.dll` (for example from `pip install libclang`). The same steps run in GitHub Actions (`.github/workflows/build.yml`), which uploads the debug APK as an artifact.

Output: `app/build/outputs/apk/debug/app-debug.apk`. Without the native library the app still builds, but scene wallpapers can't be rendered live.

Release builds are signed with the key described in a git‑ignored `keystore.properties` (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`); without it they fall back to the debug key.

### Tests

```
./gradlew testDebugUnitTest      # JVM tests: workshop details, scene.pkg / .tex parsing, download queue and index
scripts/test-native.sh           # Rust tests of the vendored scene renderer (host toolchain only)
```

---

## 简体中文

在手机上直接浏览、搜索、下载 **Wallpaper Engine** 创意工坊壁纸，并设为动态壁纸：**视频**、**场景**（原生 Rust 渲染器实时渲染）和**网页**壁纸，包括随音乐律动的壁纸。

> **非官方项目**，与 Wallpaper Engine 及 Valve 无关。需要一个**已购买 Wallpaper Engine** 的 Steam 账号；App 用你自己的账号，以与 Steam 客户端 / SteamCMD 相同的方式下载内容。

### 功能

- 登录 Steam 账号（密码 + Steam 令牌：手机 App 批准、令牌验证码或邮箱验证码）。只保存 Steam 的 refresh token，不保存密码。
- 浏览创意工坊：排序（热门、好评、订阅最多、最新、最近更新）、搜索（搜索结果也能排序），按类型、标签、**分辨率**（竖屏手机分辨率排在前面）和内容分级筛选。
- **我的订阅**：列出 Steam 账号订阅的壁纸（不会自动下载）。可在详情页订阅或取消订阅。
- 壁纸详情和预览图；点击任意标签即可浏览该标签。
- 后台下载队列，通知栏显示进度；可调整顺序、设为下一个下载、取消下载。
- 文件导出到 `Download/WallpaperEngine/<壁纸ID>/`。下载列表按类型（场景 / 视频 / 网页 / 预设 / 应用）标注，文件缺失的条目会标出，可重新下载或删除。
- 可在下载页面**扫描 `Download/WallpaperEngine`**，把已有的壁纸加入列表（例如从电脑 `steamapps/workshop/content/431960/<ID>` 复制过来的，或重装前下载的）。需要“所有文件访问权限”，只在扫描时请求。

#### 设置壁纸

每个已下载的壁纸按可用方式各有一个按钮，并附说明各自优缺点。

- **场景**壁纸（scene.pkg）由原生渲染器在 GPU 上实时渲染（Rust + OpenGL ES，基于 [apolline-scene](https://github.com/Pisosenie/apolline-scene)）。支持着色器、特效、粒子、骨骼动画、视频纹理、文字图层和场景脚本（相机、动画图层）；视差跟随手机倾斜，触摸可作为光标传给脚本。
  - 需要 Wallpaper Engine 自带的 `assets` 文件夹（着色器、材质），App 不内置：从电脑安装目录（Steam app 431960）复制，或用 **导入内置资源** 选择。
  - 针对手机屏幕的逐壁纸构图：左右平移、缩放、把边缘图层移进屏幕、隐藏单个图层。帧率和倾斜强度可调。
  - 暂不支持的特效会被跳过而不是整个场景失败，详情页会列出。缺失的字体可以指定手机上的字体文件。
  - 其它方式：渲染一帧设为静态图片，或转换为 MP4 循环视频（实验性）。
- **网页**壁纸直接在 WebView 中作为动态壁纸运行，支持壁纸自带的用户选项（修改立即生效）、触摸输入和预设。
  - **随音乐律动**：Wallpaper Engine 的音频频谱和媒体信息接口（标题、歌手、封面、进度）由手机的媒体播放提供。使用安卓的播放音频捕获（需要麦克风权限和一次录屏确认；只分析媒体音频，不录制任何内容），媒体信息需要通知访问权限。默认关闭。
  - 其它方式：网页截图设为静态壁纸，或录制约 10 秒转为视频壁纸。
- **视频**壁纸用内置播放器播放（系统动态壁纸列表里也有“WE 视频壁纸”，带独立设置页），也可以把第一帧设为静态壁纸。
  - 效果：黑色或白色的状态栏遮罩、模糊、饱和度，以及给低分辨率视频用的超分辨率（锐化放大）。
  - 可视化裁剪：拖动、双指缩放、旋转、镜像和翻转，方框里就是屏幕上显示的样子。
- **渲染方向**（场景、视频、网页均可逐壁纸设置）：竖屏、横屏、倒置画布，或跟随手机。
- **逐壁纸设置**：只对该壁纸覆盖全局设置。

#### 其它

- 中文 / 英文界面，浅色 / 深色 / 纯黑（AMOLED）主题。
- 从 GitHub Releases 检查并安装更新（启动时最多每 12 小时检查一次，也可在设置里手动检查）。

### 限制

- 场景渲染器是独立实现的，部分特效和脚本还画不出来，效果可能与电脑端不同。实时场景也最耗电。
- 依赖 Wallpaper Engine 电脑端专有接口的网页壁纸可能不完全可用；WebGL 或加载慢的网页截图可能是空白。
- 原生渲染器只提供 `arm64-v8a` 和 `x86_64` 版本。
- **应用**类壁纸需要 Windows 电脑端运行环境，手机上不能用。

### 安装

在 [Releases](../../releases) 下载 APK 安装（需要 Android 10 及以上）。如果之前装过不同签名的版本，需要先卸载。

### Steam“异常登录”确认

Steam 可能会在手机 App 里拦下新客户端的首次登录并提问，请这样选：

- *Where are you trying to sign in?* → **Steam Client**
- *What are you trying to do?* → **Other**

不要选 “Vote on a workshop item”“Collect a free skin” 等选项，那些是常见盗号骗局话术，选了会被拦截。
