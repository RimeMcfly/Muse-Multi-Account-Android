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
  Accounts are isolated with AndroidX WebKit multi-profile where the
  device's WebView supports it: all accounts load together at startup and
  stay online in the background, so switching is instant — no reload, no
  sign-out. Otherwise each account gets its own saved cookie jar and
  switching accounts swaps the login state (see Known limitations).
  每个账号是独立的 WebView，登录 muse.ai 后保持登录。设备 WebView 支持时
  用 AndroidX WebKit 多 Profile 隔离：所有账号打开软件就一起加载、后台保持
  在线，切换瞬间完成，不刷新、不掉线。不支持时每个账号有自己保存的
  Cookie 罐，切换账号时换登录状态（见已知限制）。
- Add accounts with the `+` button and give each a name; long-press an account
  to rename or delete it (at least one account is always kept).
  点 `+` 添加账号并起名；长按账号可改名或删除（至少保留一个）。
- Back / forward / reload buttons; the system back key walks the page history
  first.
  后退 / 前进 / 刷新按钮；系统返回键先退网页历史。
- muse.ai and the sign-in flow stay inside the account page. A link you
  tap that leads elsewhere — and any download (APK, zip, PDF, ...) — opens
  in the system browser instead, like on desktop, so it never replaces
  the chat page or silently does nothing.
  muse.ai 和登录流程留在软件页面里。你点开的外部链接、以及下载文件
  （APK、zip、PDF 等）会交给系统浏览器打开，和桌面版一样，不会顶掉对话
  页面，也不会点了没反应。
- Microphone and camera permissions are forwarded to the page (voice input
  works) and file upload is supported.
  麦克风、相机权限会转发给网页（语音输入可用），支持文件上传。
- The rail shows each account's real Muse user avatar, refreshed from the
  page; if it cannot be read, the initial letter is shown instead. A switch
  in Settings chooses user avatar or initial letter.
  左侧显示每个账号真实的 Muse 用户头像，从页面实时读取；抓不到时显示
  首字母。设置里有开关可选显示用户头像还是首字母。
- Phone control, like the desktop app: every account's Muse can see the
  screen and tap / swipe / type through the same channel and token. See
  "Phone control" below.
  手机控制，和桌面版一样：每个账号的 Muse 都能通过同一条通道和同一份
  令牌看屏幕、点按、滑动、输入。见下面「手机控制」。
- Calm low-saturation gray-blue UI. The frame (rail, buttons, panels,
  status bar) follows the current account's Muse appearance — light or
  dark as set in Muse, or the system when Muse is set to follow it.
  The page lays out at desktop width so Muse's own Settings dialog shows
  in full, at one fixed size, instead of being cut off or resizing
  between sections.
  低饱和灰蓝界面。边框（左侧栏、按钮、面板、状态栏）跟随当前账号 Muse
  的外观——在 Muse 里设浅色就是浅色、设深色就是深色，Muse 设为跟随
  系统时边框也跟随系统。网页按桌面宽度排版，Muse 网页里的设置弹窗
  完整显示、大小固定，不会被屏幕底部截断，切不同设置页也不跳大小。

## Install / 安装

Download `Muse-Multi-Account-Android-1.0.0.apk` from the
[v1.0.0 release](https://github.com/RimeMcfly/Muse-Multi-Account-Android/releases/tag/v1.0.0)
and install it directly; Android may ask you to allow installing from your
browser or file manager. Requires Android 8.0 (API 26) or newer.

Every build is signed with the same fixed keystore (committed in the repo),
so a newer APK installs **over** the old one as an update — sign-ins and
settings are kept, no uninstall needed. One exception: builds from before
the fixed keystore used a different signature, so the first install of a
fixed-keystore build still needs one uninstall + reinstall (sign in again
once); after that, updates keep everything.

从 [v1.0.0 发布页](https://github.com/RimeMcfly/Muse-Multi-Account-Android/releases/tag/v1.0.0)
下载 `Muse-Multi-Account-Android-1.0.0.apk` 直接安装；系统可能会要求允许
从浏览器或文件管理器安装。需要 Android 8.0（API 26）或更高版本。

每个版本都用同一把固定密钥签名（密钥文件就在仓库里），新版 APK 直接
覆盖安装旧版即可更新，登录状态和设置都会保留，不用卸载。只有一个例外：
固定签名之前的旧版签名不同，第一次装固定签名版时仍需卸载重装一次
（重新登录一次），之后每次更新都保留登录。

## Usage / 用法

1. Open the app and sign in to Muse with your first account.
   打开应用，用第一个账号登录 Muse。
2. Tap `+` on the left rail, name the account, and sign in with the next one.
   点左侧 `+`，给账号起名，再登录下一个账号。
3. Tap an avatar to switch; every account stays signed in and online.
   点头像切换账号，每个账号都保持登录、同时在线。
4. Long-press an avatar to rename or delete that account. Deleting an account
   also clears its sign-in data.
   长按头像可改名或删除账号，删除会同时清除该账号的登录数据。
5. Tap "设置" (Settings) on the left rail for phone control and the avatar
   switch; tap any avatar to go back to the conversation.
   点左侧「设置」打开手机控制和头像开关；点任意头像回到对话。

## Phone control / 手机控制

The app runs a small MCP service on the phone (port 8765). With the control
switch on and the accessibility service enabled, a Muse can read the screen
and control taps, swipes and typing — the same tools as the desktop app.
All accounts' Muses share one channel and one token.

软件在手机上运行一个小的 MCP 服务（端口 8765）。打开操控开关并开启无障碍
服务后，Muse 就能看屏幕、点按、滑动、输入——工具和桌面版一致。所有账号
的 Muse 共用同一条通道和同一份令牌。

Setup / 设置步骤：

1. Open "设置" in the app and turn on "允许 Muse 操控" (allow Muse control).
   打开软件里的「设置」，打开「允许 Muse 操控」。
2. Tap "开启无障碍服务" and enable "Muse 多账号安卓版" in the system
   accessibility settings. This is what lets Muse see and touch the screen;
   password field values are never sent back.
   点「开启无障碍服务」，在系统无障碍设置里打开「Muse 多账号安卓版」。
   这是 Muse 看屏幕和操控的前提；密码框的内容不会回传。
3. In Settings, copy the connection token and the address. Install Tailscale
   on the phone, sign in with the same account as your other devices, and
   use its 100.x address: `http://<address>:8765/mcp`. Without Tailscale,
   use the phone's LAN address on the same Wi-Fi.
   在设置里复制连接令牌和地址。手机装 Tailscale 并登录和你其他设备相同的
   账号，用它的 100.x 地址：`http://<地址>:8765/mcp`。没装 Tailscale 时
   用同一 Wi-Fi 下的局域网地址。
4. Give the address and token to Muse. Keep the app open while Muse works;
   if the system clears the app, reopening it restarts the service.
   把地址和令牌给 Muse。Muse 干活时保持软件打开；软件被系统清掉后，
   重新打开即可恢复服务。

Safety / 安全：

- Control is off by default. With the switch off, Muse can only look.
  操控默认关。关掉时 Muse 只能看，不能动。
- "每次操控前确认" asks you before every single action.
  「每次操控前确认」会每一步先弹窗问你。
- The red "立即急停" (emergency stop) button in Settings turns control off
  immediately.
  设置里的「立即急停」按钮按一下立刻关掉操控。
- The token is the connection password; without it nobody can connect.
  Replace it any time with "更换令牌".
  令牌就是连接密码，没有它谁都连不上。随时可点「更换令牌」换掉。

## Page won't load / 网页打不开

If muse.ai does not load, the app first probes common local proxy ports
(7890, 10809, 10808, ...) on 127.0.0.1 and automatically uses the first one
that can reach auth.muse.ai; it also retries a few times before showing its
own error page. The usual cause is proxy / VPN rules that do not cover
`*.muse.ai`, so the direct connection gets reset: add `*.muse.ai` to your
proxy rules and "Muse 多账号安卓版" to your proxy / VPN app list. You can
also open Settings in the app, tap "自动探测" (auto-detect), or fill in
"本机代理" (local proxy) yourself, for example `127.0.0.1:7890` (SOCKS5:
`socks5://127.0.0.1:10808`). With a proxy set, all page traffic goes
through it. Clearing it restores the system default and stops auto-fill.

如果 muse.ai 打不开，软件会先自动探测本机常见代理端口（7890、10809、
10808 等），找到能连 auth.muse.ai 的就自动使用，并自动重试几次，仍不行
才显示软件内的错误页。最常见原因是代理 / VPN 规则没覆盖 `*.muse.ai`，
直连被重置：把 `*.muse.ai` 加入代理规则，并把「Muse 多账号安卓版」
加入代理 / VPN 的应用列表。也可以打开软件「设置」，点「自动探测」，或在
「本机代理」里自己填，例如 `127.0.0.1:7890`（SOCKS5 填
`socks5://127.0.0.1:10808`）。填了代理后页面流量全部走代理。清空则恢复
系统默认，之后不再自动填。

## Known limitations / 已知限制

- On a device whose WebView lacks multi-profile support (AndroidX WebKit
  `MULTI_PROFILE`), accounts are isolated with per-account cookie jars
  instead: switching accounts saves the current login cookies, clears
  cookies and web storage, restores the target account's cookies and
  reloads. It works on any device; the only cost is a page reload on
  every switch. Settings shows which isolation mode is in use.
  设备的 WebView 不支持多 Profile（AndroidX WebKit 的 `MULTI_PROFILE`）时，
  改用每账号独立 Cookie 罐隔离：切换账号时保存当前登录 Cookie、清空
  Cookie 和网页存储、恢复目标账号的 Cookie 并重新加载。任何设备都能用，
  代价是每次切换要重新加载页面。设置里会显示当前用的隔离方式。
- Phone control needs the accessibility service, and screenshots need
  Android 11 or newer. The service runs while the app process is alive, so
  keep the app open (and exempt it from battery optimization if your phone
  kills background apps aggressively).
  手机控制需要开启无障碍服务，截图需要 Android 11 或更高版本。服务随软件
  进程运行，使用时保持软件打开；如果手机杀后台很厉害，把本软件加入电池
  优化白名单。
- This is a WebView wrapper around muse.ai, not the official Muse app. It
  keeps the native mobile page (device user agent, no injected viewport or
  dialog CSS, no periodic page polling) so it stays light and smooth;
  background accounts stay online without being drawn.
  这是 muse.ai 的 WebView 套壳，不是 Muse 官方应用；它保持原生移动页面
  （设备自己的标识、不注入视口/弹窗样式、不定时扫描页面），轻快流畅；
  后台账号保持在线但不绘制。
- The release APK is signed with the fixed keystore committed in this repo
  (`app/release.keystore`, password in `app/build.gradle.kts`) so updates
  install over old versions. That is a personal-project trade-off: anyone
  can build a same-signed APK. If you fork this for wider distribution,
  sign it with your own private release key.
  发布 APK 用仓库里提交的固定密钥签名（`app/release.keystore`，密码写在
  `app/build.gradle.kts` 里），这样新版能覆盖更新。这是个人项目的取舍：
  任何人都能打出同签名的 APK。如需分发，请换自己的私有正式签名。

## Build / 构建

```bash
gradle :app:assembleRelease
```

Requires JDK 17 and Android SDK 34. GitHub Actions builds the APK on every
push to `main` and overwrites the v1.0.0 release asset.

需要 JDK 17 和 Android SDK 34。GitHub Actions 在每次 push 到 `main` 时构建
APK 并覆盖发布 v1.0.0。

## License

MIT
