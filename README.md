# Muse 多账号安卓版 / Muse Multi-Account Android

A small personal Android app for using several Muse accounts side by side on
one phone. It is the Android counterpart of
[Muse Multi-Account Desktop](https://github.com/RimeMcfly/Muse-Multi-Account-Desktop).

一个在手机上同时使用多个 Muse 账号的小工具，是
[Muse 多账号桌面版](https://github.com/RimeMcfly/Muse-Multi-Account-Desktop)
的安卓版。

## Features / 功能

- Account avatars in a vertical rail on the left; tap one to switch accounts.
  左侧竖排账号头像，点哪个切换到哪个账号。
- Each account is its own WebView signed in to muse.ai and stays signed in.
  Accounts are isolated with AndroidX WebKit multi-profile, so cookies and
  storage never mix between accounts.
  每个账号是独立的 WebView，登录 muse.ai 后保持登录。账号之间用 AndroidX
  WebKit 多 Profile 隔离，Cookie 和存储互不干扰。
- Add accounts with the `+` button and give each a name; long-press an account
  to rename or delete it (at least one account is always kept).
  点 `+` 添加账号并起名；长按账号可改名或删除（至少保留一个）。
- Back / forward / reload buttons; the system back key walks the page history
  first.
  后退 / 前进 / 刷新按钮；系统返回键先退网页历史。
- Microphone and camera permissions are forwarded to the page (voice input
  works), file upload is supported, external links open in the system
  browser, and OAuth sign-in popups open in an in-app window.
  麦克风、相机权限会转发给网页（语音输入可用），支持文件上传，外部链接跳
  系统浏览器，OAuth 登录弹窗在应用内打开。
- Calm low-saturation gray-blue UI, dark mode follows the system.
  低饱和灰蓝界面，深色模式跟随系统。

## Install / 安装

Download `Muse-Multi-Account-Android-1.0.0.apk` from the
[v1.0.0 release](https://github.com/RimeMcfly/Muse-Multi-Account-Android/releases/tag/v1.0.0)
and install it directly. The APK is signed with a debug key so it installs
without any keystore setup; Android may ask you to allow installing from your
browser or file manager. Requires Android 8.0 (API 26) or newer.

从 [v1.0.0 发布页](https://github.com/RimeMcfly/Muse-Multi-Account-Android/releases/tag/v1.0.0)
下载 `Muse-Multi-Account-Android-1.0.0.apk` 直接安装。APK 用 debug 签名，
不用准备密钥即可安装；系统可能会要求允许从浏览器或文件管理器安装。需要
Android 8.0（API 26）或更高版本。

## Usage / 用法

1. Open the app and sign in to Muse with your first account.
   打开应用，用第一个账号登录 Muse。
2. Tap `+` on the left rail, name the account, and sign in with the next one.
   点左侧 `+`，给账号起名，再登录下一个账号。
3. Tap an avatar to switch; every account stays signed in.
   点头像切换账号，每个账号都保持登录。
4. Long-press an avatar to rename or delete that account. Deleting an account
   also clears its sign-in data.
   长按头像可改名或删除账号，删除会同时清除该账号的登录数据。

## Known limitations / 已知限制

- Account isolation needs a WebView with multi-profile support (AndroidX
  WebKit `MULTI_PROFILE`, available in recent Android System WebView /
  Chrome versions). On a device whose WebView does not support it, the app
  falls back to a single shared profile: accounts then share one Muse login,
  and signing in to one account signs the others into the same account.
  Updating Android System WebView usually fixes this.
  账号隔离需要支持多 Profile 的 WebView（AndroidX WebKit 的
  `MULTI_PROFILE`，较新的 Android System WebView / Chrome 都支持）。如果
  设备的 WebView 不支持，应用会降级为单 Profile：所有账号共用一个 Muse
  登录，登一个账号其他账号也会变成同一个。更新 Android System WebView
  一般能解决。
- This is a WebView wrapper around muse.ai, not the official Muse app; page
  behavior follows the mobile web version.
  这是 muse.ai 的 WebView 套壳，不是 Muse 官方应用；页面表现以移动网页版
  为准。
- The release APK is debug-signed for easy personal installation. If you fork
  this for wider distribution, sign it with your own release key.
  发布 APK 用 debug 签名，方便个人直接安装。如需分发，请换自己的正式签名。

## Build / 构建

```bash
gradle :app:assembleRelease
```

Requires JDK 17 and Android SDK 34. GitHub Actions builds the APK on every
push to `main` and, on manual runs, overwrites the v1.0.0 release asset.

需要 JDK 17 和 Android SDK 34。GitHub Actions 在每次 push 到 `main` 时构建
APK，手动触发时覆盖发布 v1.0.0。

## License

MIT
