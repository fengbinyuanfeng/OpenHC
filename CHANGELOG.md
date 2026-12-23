# 更新记录

## 未发布

### 外置蓝牙加电自加载与后台默认授权修复（versionCode 367）

车主反馈：车机加电、APP 自动启动后外置蓝牙没有加载好，要退出 APP 重新进来、在 USB 授权框里勾上
「默认情况下用于该 USB 设备」再点确认才加载成功。

对照 AOSP 安卓 4.2.2（API 17）源码（`UsbSettingsManager` / `UsbPermissionActivity` / `UsbConfirmActivity` / `UsbHostManager`）
查到两个叠加原因：

- **系统「默认应用」只在设备接入路径生效，且要求 Manifest 设备过滤器匹配**：4.2.2 的 `UsbManager.requestPermission`
  不查已保存的默认包名，只要本次插入没有临时权限就弹框；而 `UsbSettingsManager.deviceAttached` 只有在应用的
  `USB_DEVICE_ATTACHED` Manifest 过滤器匹配接收器、且组件处于启用状态时，才拿保存的默认包名去静默授权并拉起界面。
  原来的 `usb_device_filter.xml` 只列了华为/荣耀手机的 VID/PID，不含 CSR8510——所以就算勾过「默认用于该设备」，
  加电时系统也在第 0 步因为「没有匹配的应用」直接返回，从不静默授权（安卓对 USB 临时权限在设备移除/重启后本来就会清除）。
- **应用启动时在后台弹授权框会被主界面盖住**：`ExternalBluetoothBootstrap` 在 `Application.onCreate` 里发现没权限就直接
  `requestPermission`，紧接着开机自启逻辑把 `MainActivity` 带到前台，系统授权框被压在后面，表现就像「启动后根本没加载」。
  而退出重进后由设置页在前台点「启用」时，弹框正常显示在前台，勾默认 + 确认后自然就能加载。

**为什么不能纯后台代码直接写「默认允许」**：`grantDevicePermission` 和 `setDevicePackage`（往 `usb_device_manager.xml`
写默认应用）在 4.2.2 都要签名级权限 `MANAGE_USB`（本版已核对 `UsbService.java` 的 `enforceCallingOrSelfPermission`，
v364 实车反射也实测被 `SecurityException` 拒绝）。所以走系统自己的「默认应用」机制来实现后台免点授权。

改动内容：

- 新增独立的接收器拉起别名 `.UsbBtAttachAlias`（常启用，不随手机「插线时不再弹窗」开关启停）和
  `res/xml/usb_bt_device_filter.xml`：包含 CSR8510（`2578:1`）和标准蓝牙接口类 `224/1/1`。
  系统记住默认应用后，加电枚举到接收器就会**在后台直接授予 USB 权限**，不需要弹框。
- `MainActivity.handleUsbAttach` 区分拉起自己的 USB 设备：是外置蓝牙接收器时只加载外置蓝牙协议栈，不再误当成手机插线
  （不会触发有线会话，也不改手机「插线时不再弹窗」的标记）。
- `ExternalBluetoothBootstrap` 重做自启流程：
  - 进程启动和每次界面进入前台都会触发检查，并每 4 秒定时补查直到协议栈跑起来（覆盖车机加电时 dongle 比应用晚几秒枚举的情况）；
  - 有 USB 权限就自动后台起栈（带冷却，失败后不会每几秒把接收器反复 Reset）；
  - 没权限时先多复查几轮、给系统静默授权留出落地时间；只在**界面已经可见**时才补弹一次授权框（不再在 Application 后台盲弹），
    用户点过「取消」后本次前台不再反复弹；全程把关键节点写进诊断日志文件，方便实车核对。

**装后注意（只需一次）**：安卓 4.2.2 在应用更新、USB 过滤器发生变化时，会把匹配的新过滤器对应的旧「默认应用」记录清掉一次。
所以装上 v367 后的**第一次**如果弹出 USB 授权/确认框，请勾上「默认情况下用于该 USB 设备」再点确定；这次保存后过滤器不再变，
之后每次车机加电都会在后台自动授权并加载外置蓝牙，不用再退出重进、也不用再勾选。

### 外置蓝牙无线实车投屏打通 + 挂断微信电话闪退修复（versionCode 366）

v365 实车日志确认：**外置 CSR8510 A10（用户态协议栈）已经在 MX9A0 车机上完成扫码配对、蓝牙握手加密、热点协商和
无线画面投屏，连续投屏约 10.5 分钟**（19:35:30～19:46:00），期间解码延迟约 7～10ms、画面正常。随后挂断微信电话时程序退出。
本版根据这份日志修复：

- **挂断电话闪退（根因已定位）**：安卓 4.2.2（API 17）的 `ServerSocket` / `Socket` 还没有实现 `java.io.Closeable`
  （API 19 才实现）。无线会话收尾先执行「关监听」，把关监听动作交给收 `Closeable` 的 `closeQuietly` 时，运行时强转
  直接抛 `ClassCastException`，后面的结束事件（`Ended`）没来得及发出去；协议线程第一次接住后，在 `finally`
  清理剩余监听时又抛一次，变成线程未捕获异常把整个进程带走。桌面电脑跑单测时 JDK 的 `ServerSocket` 实现了
  `Closeable`，所以单测发现不了。
  现在改成按 `ServerSocket` / `Socket` / `DatagramSocket` 具体类型重载的 `closeQuietly`，`Resource.close()` 与
  协议线程 `finally` 收尾的每一步都各自兜底异常，保证结束信号和线程回收一定走完。
- **无线执行器异常不再「看不见根因」**：执行器内部日志原来只写 logcat（车机普通应用读不到 logcat，导出诊断文件里也没有），
  改走同时落盘的 `DiagLog`；执行器意外结束时额外把完整异常堆栈写进诊断日志文件（不受「记录连接日志」开关影响）。
- **微信通话中途被对方以外的车机应用短暂抢焦点、通话声音被静音最长约 11 秒**：日志显示通话中车机两次收到系统的
  `AUDIOFOCUS_LOSS_TRANSIENT`（19:45:30、19:45:35），策略层把通话音量设成静音，直到 19:45:46 拿回焦点，而期间手机
  一直在推通话声音。现在通话进行中（`CallPhase.ACTIVE`）忽略外部「暂时失去焦点」的本地静音；真正被长期抢走（`LOSS`）
  仍然照常静音放弃。挂断后的焦点释放和音乐恢复逻辑不变。
- **音乐中途断流、自动重发 SETUP 手机不理**：日志显示 19:44:21 起媒体音频包停发（停在 97032 包），画面正常、手机没放弃
  媒体焦点；自动重试了 2 次 SETUP（CSeq 3、4），手机都已进入推流态、直接不回包，最后弹出声音中断提示。
  现在自动重发 SETUP 的同时，给手机发一次「暂时失去媒体焦点 → 800ms 后拿回焦点」通知，促使手机音频路由把媒体输出重新切回 HiCar。

**验证状态**：上述根因和现象均来自车主 2026-12-22 19:46 导出的 v365 实车日志；代码改动通过单元测试与编译，
v366 的挂断、通话抢焦点、断流恢复效果待装车复测。

### 外置蓝牙开关在安卓 4.2.2 上报错退出的兜底修复（versionCode 365）

车主反馈：打开「设置 → 使用外置蓝牙」，车机上程序直接报错退出（反馈时接收器插在电脑上）。

没拿到车机崩溃文件前不能认定唯一根因，所以这次把外置蓝牙这条路上**所有会带走进程的出口全部收住**，
并且出错时把完整堆栈写进诊断日志（不受「记录连接日志」开关影响），让后续定位有凭据：

- 设置页「使用外置蓝牙」开关、展开面板上的「启用 / 停止 / 可被发现 / 重新检测」按钮，以及启用结果回调、
  异步重画（`Handler.post`）：统一包在 `try/catch (Throwable)` 里，出错弹一句原因并把完整堆栈写进诊断日志。
- 无线调度 `OpenHC-Wireless` worker 线程（`post` 里所有后台任务，含切外置蓝牙后的 `refreshIdleStatus`）：
  捕获 `Throwable`，记日志、不再让整个进程闪退。
- USB 授权申请 `UsbBtPermission.request`：接收器权限查询、广播接收、`onResult` 回调全部保护；注册接收器失败直接回调 false。
- 启动自启 `ExternalBluetoothBootstrap.install`（在 `Application.onCreate` 里同步执行）与 USB 插拔广播：
  收住所有 `Throwable`，避免开关状态已存成「开」之后应用一启动就崩。
- `UsbBluetooth.stop()` 与改名、可被发现：不再向调用方（主线程）抛异常；初始化线程保证 `busy` 一定清掉。
- USB 初始化链与 HCI 传输层（`UsbBtController` / `UsbHciTransport`）：
  - `UsbDeviceConnection#setInterface` 是 API 21 才有的方法，这台 4.2.2（API 17）上没有，只有接收器真插在
    车机上并跑到认领接口那一步才会触发，抛出的 `NoSuchMethodError` / `VerifyError` 属于 `Error`，原来的
    `catch (RuntimeException)` 接不住。现在按系统版本判断，API 21 以上才调。
  - 传输层收发命令、事件线程与 ACL 线程对 `bulkTransfer` 和上层回调的捕获一律放宽到 `Throwable`，
    协议栈里某个类在运行时校验失败（`VerifyError`）也不会把事件/收包线程变成整机闪退。
  - 初始化线程捕获 `Throwable` 后额外把完整堆栈写进诊断日志。

**实车未验证**：需要车主在车机上重新打开开关验证。若还报错，直接「导出日志」发回诊断日志即可看到本次记录的异常堆栈。
注意：外置蓝牙要用的是**插在车机 USB 口上**的接收器；插在电脑上只是用来检查设备，车机用不到。

其余与 364 相同。

### 音乐断流之后一律提前起播（versionCode 364）

362 的实车日志加上手机侧日志（`hdc` 拉的 12-22 07:39～08:34 持久化 hilog）查清了两次断流：

- **第一次（约 6 秒）**：每次连上车，HiCar 的桌面地图页（`carsystemui.carlauncher.pages.MapMaskForSmallScreen`）
  都会在连上后 3～4 秒**冷启动高德地图**（`com.amap.hmapp`，07:44:23.2 和 07:47:58.4 两次都记到了）。
  高德启动期间手机自己的音频会话管理在 07:44:25.4 判「别的会话在播」，音乐会话被打断，
  07:44:28.7 音乐应用才重新注册输出设备、07:44:29.8 手机重新向车机要媒体焦点。
- **第二次（约 3 秒）**：手机那边没有任何日志，车机这边链路正常（最大入站间隔 109ms、入站字节比平时还多），
  是手机停发音频；正好落在车机切页面（onPause 07:45:06.350）那一刻。数据 07:45:07.0 回来过一阵又断断续续。

车机改不了手机，能做的是别把「断 0.7 秒」拖成「静音 3 秒」：

- **放空之后一律提前起播**（[AudioPlayer]）：363 只在「放空后空了 1.2 秒以上」才提前起播，上面这两种都够不着。
  现在放空之后攒够 150ms 就接着放（之前要攒满 730ms 起），接连放空时这个门槛跟着自适应加厚一起涨，
  免得供数一直跟不上时反复「起播即断」。按日志估算：第一次少等约 1.7 秒，第二次少等约 2 秒。

断流本身发生在手机侧（高德冷启动打断音乐会话），车机上没有改动能让它不停。

**实车未验证**：编译和单元测试通过。

[AudioPlayer]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/media/AudioPlayer.kt

其余与 363 相同。

### 切到别的页面再回来不再黑屏几秒；音乐断流之后少等半秒（versionCode 363）

车主 12-22 早上的实车日志（v362）：音乐断了两次；车机客户端切到别的页面再切回来，画面要黑 5 秒左右才出来。

- **切页面不再等手机的关键帧**（[VideoDecoder]）：这台车机是安卓 4.2.2，建不出占位 Surface（ImageReader 是 API 19 才有），
  以前切到别的页面时只能把解码器和缓存一起放掉，回来时只能等手机的下一个关键帧——手机 60 帧一个关键帧，
  实测黑屏 3.2 秒和 4.2 秒，界面层还要再等 3 秒才补发 PLAY。现在**停靠**：解码器照样释放，缓存留着继续收帧
  （记为已送、不送进解码器），Surface 回来时建解码器、从缓存里最近的关键帧重放，只上屏最后一帧。
  缓存超过上限（600 帧 / 16MB）丢过历史时照旧等关键帧；重放完 3 秒手机还是没送新帧时也回到等关键帧。
- **断流之后提前起播**（[AudioPlayer]、[AudioJitterQueue]）：日志里两次断流都是手机那边停供（我们这边协议线程、
  TCP 接收窗口、视频流都没停），恢复之后我们还要重新攒满 730～930ms 才出声。现在放空之后队列空了 1.2 秒以上
  才又有数据（说明手机是真的断过供）时，攒到 150ms 就接着放；放空后很快就有数据的那种照旧攒满门槛。

车机这边能做的只有把恢复时间缩短：断流本身发生在手机侧（日志里手机先停供 4～5 秒，再重新申请音频焦点、
一次补发一批），车机上没有任何改动能让它不停。

**实车未验证**：编译和单元测试通过。

[VideoDecoder]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/media/VideoDecoder.kt
[AudioPlayer]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/media/AudioPlayer.kt
[AudioJitterQueue]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/media/AudioJitterQueue.kt

其余与 362 相同。

### 外置 USB 蓝牙：车机没有可用蓝牙时，用 USB 接收器补上无线连接（versionCode 362）

这台车机的系统蓝牙是厂商私有的，应用层开不了 RFCOMM 监听，无线连接一直用不了。车主插了一个 CSR8510 A10
USB 蓝牙接收器，这一版把「自己当蓝牙主机」的这套协议栈接进来：蓝牙这一段不再走车机的系统蓝牙。

- **自建蓝牙协议栈**（[UsbBtHost]、[UsbBtController]、[UsbHciTransport]）：应用直接读写 dongle 的
  HCI 端点，自己做 L2CAP、RFCOMM、SDP、ATT。认 dongle 只看接口形态（类 0xE0 / 子类 0x01 / 协议 0x01 +
  事件端点 + 两个批量端点），不认厂商号产品号，所以 CSR8510、RTL8761、BCM20702 这类成品都能用；
  需要先下载厂商固件的定制模块不行。
- **设置页多「使用外置蓝牙」开关**（[SettingsView]）：打开后展开状态面板——卡在哪一步、认到的是哪颗芯片、
  分到的蓝牙地址、是否可被发现。开着时二维码里的地址、蓝牙监听、车机主动回连（「车机主动连接」）、
  「手机连上就自动连接」全部走 dongle；地址由 dongle 自己提供，不用手填。
- **无线调度接上外置通道**（[WirelessController]）：外置模式下不再要求系统蓝牙适配器存在或开着；
  dongle 还没就绪时开始连接会提示「外置蓝牙接收器还没就绪」，就绪后自动清掉这条提示。
  「车机主动连接」列表改列和 dongle 配对过的手机。
- **手机连上 dongle 的事件**（[UsbBluetooth]）：外置模式下系统不发 `ACTION_ACL_CONNECTED`，
  「手机蓝牙连上就自动连接」改由 dongle 自己报的事件驱动。

没做：扫码连接时不做 BLE 广播（这颗芯片不能同时扫描和广播，广播会把扫描关掉，手机扫不到二维码里的地址），
所以车机主动回连那一侧还没有信标，理论上要靠「快速回连」或手动点。

**实车未验证**：编译和单元测试通过，插上 dongle 能不能连上还没在车上试过。

[UsbBtHost]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/usbbt/UsbBtHost.kt
[UsbBtController]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/usbbt/UsbBtController.kt
[UsbHciTransport]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/usbbt/UsbHciTransport.kt
[UsbBluetooth]: app/src/main/kotlin/io/github/gcbond/openhc/usb/UsbBluetooth.kt
[WirelessController]: app/src/main/kotlin/io/github/gcbond/openhc/wireless/WirelessController.kt
[SettingsView]: app/src/main/kotlin/io/github/gcbond/openhc/ui/SettingsView.kt

其余与 361 相同。

### 插线时少点「确定」：先试一次静默 USB 授权（versionCode 361）

车主反馈每次插线都要勾选、点确定（照片里两个系统框：「允许应用"图库"访问该 USB 设备吗？」和「要在连接此 USB 设备时打开OpenHC吗？」）。
这两个框都是系统 UI（`com.android.systemui.usb`），不是 OpenHC 的界面：

- **先试一次静默授权**（[UsbSilentGrant]，在 [WiredSession] 每段授权前调用）：反射调 `IUsbManager` 的
  `grantDevicePermission(设备, 本应用 uid)` 和 `setDevicePackage(设备, 本应用包名, userId)`——前者免掉授权框，
  后者让系统下次插线直接授权并拉起本应用、连「用哪个应用打开」都不问。只在安卓 4.2～4.4 上试、全走反射，
  任何异常都只记一行日志后照旧走授权框，连接行为不变。原版安卓 4.2 里这两件事要 `MANAGE_USB`（签名级）权限，
  普通应用会被拒（`UsbService` 里 `enforceCallingOrSelfPermission`）；车机厂商改过的系统不一定还查，
  所以实车日志里看这一行的结果就知道有没有戏。
- **设备摘要日志补上设备级子类/协议**（[UsbDescriber]）：系统记「默认应用」是按「厂商号 + 产品号 + 设备级类/子类/协议」
  记的，普通状态和 USB 网卡状态如果这三项一样，勾一次「默认使用」两个状态都覆盖。

仍然做不到的：图库那个框是图库自己申请的授权，OpenHC 不能替它点（授权要 `MANAGE_USB`，也不该替别的应用授权）。

[UsbSilentGrant]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/usb/UsbSilentGrant.kt
[WiredSession]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/usb/WiredSession.kt
[UsbDescriber]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/usb/UsbDescriber.kt

其余与 360 相同。

### 分流时不再多垫缓冲：TCP 接收窗口缩放，声音回到约 0.8 秒延迟（versionCode 360）

车主不接受 359 的代价（声音比画面晚约 1.5 秒、导航晚约 0.7 秒），这一版把延迟还回去，同时留住「导航和音乐分开送」：

- **撤掉分流时多垫的 750ms**（[AudioOutput]）：4.x 有线回到垫底 650ms（起播门槛约 730ms、稳态约 0.8 秒，与 358 相同），
  分流仍默认开（导航单独一路、播报时不压低音乐）。媒体突发上限加宽 2500ms 保留（补发时整段留下，由稳态削峰慢慢压回）。
- **根因：车机 TCP 接收窗口太小**（[TcpConnection]、[UserSpaceStack]）：用户态协议栈原来通告 64KB、不缩放的窗口，
  USB 网卡一个来回约 0.2 秒，手机→车机吞吐被压在 0.3MB/s 上下——音乐单路（PCM 约 0.2MB/s）加视频刚好够；
  分流后两路 PCM 再加视频顶到上限，手机的音频发送在播报那阵被窗口卡住：播报时停供、播完约 2 倍速补发（12-09 实车
  日志里的「暂停约 1 秒、补发丢 2 秒多」）。现在按 RFC 7323 在 SYN / SYN+ACK 里带窗口缩放选项（`WINDOW_SCALE = 6`，
  以 64 字节为单位，接收缓冲 1MB 通告成 16384，对端可同时有 1MB 在途；SYN 自己的窗口字段不缩放）；对端 SYN 没带
  这个选项时退回原样（不缩放、64KB 封顶）。接受连接时日志记一行协商到的窗口缩放因子，下次实车日志可核对。
  补 5 个单元测试（[TcpConnectionTest] 3 个、[UserSpaceStackTest] 2 个）。
- **放空自适应上限 400 → 600ms**（[AudioPlayer]）：万一手机还是停供，接连放空时缓冲从 650ms 自动加厚到最多
  1250ms（约 1.42 秒延迟）兜底；[AudioLatencyTuningTest] 跟着更新。

已知取舍：分流开着时若手机在播报开始仍停供（要等实车日志验证），前一两句播报可能放空一次，之后自动加厚到不再断。
关掉「导航和音乐分开送」仍是旧的混送方式（手机自己压低音乐）。

[AudioPreferences]: app/src/main/kotlin/io/github/gcbond/openhc/settings/AudioPreferences.kt
[AudioOutput]: app/src/main/kotlin/io/github/gcbond/openhc/audio/AudioOutput.kt
[AudioFocusPolicy]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/media/AudioFocusPolicy.kt
[AudioTuning]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/media/AudioTuning.kt
[AudioPlayer]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/media/AudioPlayer.kt
[TcpConnection]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/net/tcp/TcpConnection.kt
[UserSpaceStack]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/net/stack/UserSpaceStack.kt
[AudioFocusPolicyTest]: platform/src/test/kotlin/io/github/gcbond/openhc/platform/media/AudioFocusPolicyTest.kt
[AudioLatencyTuningTest]: platform/src/test/kotlin/io/github/gcbond/openhc/platform/media/AudioLatencyTuningTest.kt
[TcpConnectionTest]: platform/src/test/kotlin/io/github/gcbond/openhc/platform/net/tcp/TcpConnectionTest.kt
[UserSpaceStackTest]: platform/src/test/kotlin/io/github/gcbond/openhc/platform/net/stack/UserSpaceStackTest.kt

其余与 358 相同。

### 连续播报焦点计时修正：新一轮申请不再沿用上一轮的停声时间（versionCode 358）

2026-12-20 接续只针对本车（MX9A0 有线用户态协议栈）的口径，把上游 main 12-18 里唯一还没搬的音频焦点修正补上：

- **连续播报时新一轮申请不会被上一轮的停声时间提前结束**（[AudioFocusPolicy]）：导航连续播报、微信语音这类场景，
  手机常常先为下一句申请焦点、隔一会儿才送来声音。以前申请时如果上一轮的 `soundStoppedAt` 还在，计时会接着用那个
  旧时间，申请等不到声音就被当作「声音已停」放弃，焦点断续、声音被压低或断掉。现在 `phoneRequested` 发现上一轮
  停声时间还在时先清掉它、把申请时间重置为当前时刻，让这一轮拿到完整的等待时间。补了 2 个单元测试
  （[AudioFocusPolicyTest]：`newNavigationRequestDoesNotReusePreviousStopTime`、
  `newRequestDuringHoldGetsItsOwnWaitTime`）。

[AudioFocusPolicy]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/media/AudioFocusPolicy.kt
[AudioFocusPolicyTest]: platform/src/test/kotlin/io/github/gcbond/openhc/platform/media/AudioFocusPolicyTest.kt

其余与 357 相同。

### 只留本车用得上的上游改动：视频解码线程提优先级、音频焦点两处修正、播放头停住按放空、微信语音声道粘住（versionCode 357）

2026-12-20 逐个看了 GitHub 上的同类项目：上游 GGBondLab/OpenHC 的 main（到 12-18 的合并）、LinkeZhang/OpenHC 的
main 与 android4-support、shihabal3amri/DiPlay、pojianhuaidao/HiCar、Brunooooooooooooooo/OpenHC-E01、DongShull/CarO 等。
**无线没有软件办法**：所有 HiCar 接收端都靠手机先连上车机的安卓蓝牙（RFCOMM，UUID FE35）配对握手，再切 WiFi 传数据；
MX9A0 的蓝牙模块不走安卓蓝牙栈（没有 HCI 设备、`/sys/class/bluetooth` 不存在），所以无线在这台车机上用不了，
其余项目也没有绕开安卓蓝牙的办法。

本仓库只维护这台车（MX9A0，安卓 4.2.2，有线走用户态协议栈），只搬在这台车上真正跑得到的改动（上游 11-26 ～ 12-18）：

- **视频解码线程提到画面级（紧急）**（[VideoDecoder]）：以前是显示级；车机别的应用一忙，解码线程会被晚调度几十毫秒，
  出帧跟着抖。
- **音频焦点两处修正**（[AudioFocusPolicy]）：① 媒体焦点还在出声时先不放，哪怕手机先发了「放弃媒体焦点」——手机播报前
  常这样，以前放了之后播报结束车机音量就只剩播报那一路，调不了媒体音量；② 导航、提示与语音这些短暂的一路，声音停了
  [TRANSIENT_HOLD_MILLIS]（500ms）就放，不管手机发没发「放弃」——有的手机放完不发，以前会一直拿到连接结束。
- **播放头停住也当作放空**（[AudioPlayer]）：有的车机在缓冲快空时读头会停在离尾部一小段距离不动，等不到「读头追上尾部」
  就永远算在出声，导航、语音的焦点也跟着一直不放。现在队列空着、读头 250ms 没动也按放完处理（沿用本仓库 411 的
  pause + flush + 清掉已写帧数，之后照常走放空自适应加厚）。
- **微信语音「一句话重复播好几遍」**（[LaneRouteStickiness]，来自 LinkeZhang/OpenHC 410）：微信语音这类 VoIP 在一句话
  中间来回切「用途 2（通话）」和「用途 0（没带）」，按用途算出来的声道跟着在通话和媒体之间跳；播放器按（路号, 声道）找，
  跳一次就多建一个播放器，同一份声音被切成两半各自攒缓冲、反复放空。现在一路只按（数据会话、路号）找播放器：没带用途的包
  沿用这一路原来的声道，刚建好 3 秒内的用途抖动也不换，真换了声道（通话中插进导航播报等）才重建。

没有搬的（这台车用不上，或依赖上游的界面框架）：

- 上游 `SocketRunner`（内核执行器，TUN 模式与无线用）的 TCP 关 Nagle 与按通道提线程优先级（`onThreadStart`）：这台车的
  有线走用户态协议栈（[UsbSocketRunner]），354 已把它的线程按音频级设过，用不上。
- 无线漂移补偿与「留住晚到的数据」（上游 60c2dbc / e5dc019）：只对无线有用；本仓库有线声音另有 650ms 垫底与放空加厚。
- 无线调试 WiFi 锁（53d4610）、开机连接偏好（#150）、投屏区域自动适配（bb753a1，基于上游 Compose 界面与安卓 11+
  窗口接口）：无线用不了；本地界面是 View 实现，有线投屏区域一直正常。
- 导航数字增益（dd2ee14）：纯逻辑部分可搬，但设置项要按本地 View 界面重做，默认 0dB 不改变任何声音，这次先不加。

[VideoDecoder]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/media/VideoDecoder.kt
[AudioFocusPolicy]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/media/AudioFocusPolicy.kt
[AudioPlayer]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/media/AudioPlayer.kt
[LaneRouteStickiness]: core/dmsdp/src/main/kotlin/io/github/gcbond/openhc/core/dmsdp/audio/LaneRouteStickiness.kt
[UsbSocketRunner]: app/src/main/kotlin/io/github/gcbond/openhc/connection/stack/UsbSocketRunner.kt
[TRANSIENT_HOLD_MILLIS]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/media/AudioFocusPolicy.kt

其余与 355 相同。

### 给 TCP 保活探测回 ACK；控制连接断开时记下最后一次收发是多久前（versionCode 355）

2026-12-18 晚上两次断开（17:55:20、18:12:35）：车机这边的链路统计一切正常（出向没有一次写超时或丢块，
入向没有读错），是手机的 DMSDP 设备控制连接报 `Recv failed ret:-110`（接收超时）后先发 RST 关掉控制连接、
再过 20 多秒发 TEARDOWN 结束投屏。一个很可能的原因：手机在控制连接上发的 TCP 保活探测，车机的用户态协议栈
没有回 ACK。

- **用户态协议栈给旧序号的纯 ACK（保活探测）回一个 ACK**（[TcpConnection]）：`onEstablished` 以前只对带数据的段
  回 ACK，不带数据、序号又比期望序号小的纯 ACK（保活探测就是 seq = 期望序号 - 1）直接忽略。标准 TCP 要求
  对这种段回确认，不回的话对方等不到应答会判连接失联（手机这次报的就是接收超时）。现在回一个 ACK（确认号是
  当前期望的序号）；序号正好的普通 ACK 不受影响，不会凭空多包。**这是按标准 TCP 补的洞，是不是这次断开的原因，
  要等上车验证。**
- **断开时记下控制连接最后一次收发**（[DmsdpSession] / [DmsdpOutput]）：控制连接关闭时多记一条
  `ControlLastActivity(最后收到手机：…，最后发给手机：…)`（各是关闭前多久；从没有过写「从未」），记在
  「设备控制连接被手机关闭，投屏继续」之前。下次再断，看这两个数就知道断前手机的消息还到没到、车机的保活
  还发没发出去。
- 两条互不依赖：就算这个洞不是原因，新日志也能说清下一次断开前控制连接的状况。

[DmsdpSession]: core/dmsdp/src/main/kotlin/io/github/gcbond/openhc/core/dmsdp/DmsdpSession.kt
[DmsdpOutput]: core/dmsdp/src/main/kotlin/io/github/gcbond/openhc/core/dmsdp/DmsdpOutput.kt

### 借鉴 DiPlay 的有线链路做法：搬运线程提优先级并回报是否生效 + 每 5 秒一行链路统计（versionCode 354）

2026-12-18 的日志里有一段长时间画面只有 0～8 帧/秒，同时有 241 次 USB 读超时，现有日志看不出这段时间
车机是卡在把帧写进 USB、读完一次在等下一次，还是手机根本没送。这版只加观测和线程调度，不改传输逻辑。

- **收、发、协议三条线程都申请音频优先级，并把实际生效的 nice 读回来记一行**（[UsbSocketRunner]）：
  以前接收线程只提到 DISPLAY（-4），发送线程根本没提，协议线程提了但日志里看不出有没有被系统批准。
  现在启动时各记一行「线程优先级 pump=in/out/proto nice=…」：`-16` 是音频优先级已生效，`0` 是默认，
  被拒时带 `refused=异常类名`。下一份日志能直接看出老车机（安卓 4.2.2）上到底生效没有。
- **每 5 秒一行「链路统计」**（[LinkStats]，思路借鉴 DiPlay 的 NcmLinkStats）：从第一次成功收发开始，
  每满 5 秒（或卡顿后恢复 / 下一次读超时时）记一行窗口计数：
  - 出向（车机→手机）：`outFrames`、`outBytes` 链路收下的块数和字节；`outDropped` 没收下的写次数
    （超时或失败都算）；`outWriteMaxMs` / `outWriteTotalMs` 最长一次写等多久、一共等多久；
    `queueDropped` 发送队列满丢掉的块数（以前这个数只记不报）。
  - 入向（手机→车机）：`inReads`、`inBytes` 拿到数据的次数和字节；`inFrames` 拆出的以太网帧数；
    `inTimeouts` 读超时次数；`inErrors` 读失败次数；`inGapMaxMs` 两次拿到数据之间最长隔了多久
    （拆包入队的时间也算在里面）。`windowMs` 是这一窗实际经过的时间，卡顿多久一眼可见。
  只有读超时、没有数据的链路也会每 5 秒出一行（`inReads=0 inTimeouts=10` 就是「整整 5 秒手机没送数据」）。
- **收尾一行「链路统计合计」**：链路结束（正常收尾或断链）时记整段累计，补上最后一个 5 秒窗口之后的尾巴。
- 统计只在诊断日志里多几行（每 5 秒一行），不改任何收发行为和界面。
- 借鉴来源：shihabal3amri/DiPlay 的有线 USB NCM 桥接（2026-11-30 的「Run the wired USB network pumps at
  audio priority and report where the link waits」等提交）。LinkeZhang/OpenHC 的 android4-support 与 main
  已逐个看过，322～325 及之后的改动本仓库早已合并，没有新的可搬项（上游 GGBondLab/OpenHC 之后又有新改动，见 356）。
- **仍未在车上验证**：4.2.2 会不会批准这三条线程的优先级、窗口统计在实车上的读数，都要等下一份导出日志。

[LinkStats]: app/src/main/kotlin/io/github/gcbond/openhc/connection/stack/LinkStats.kt
[UsbSocketRunner]: app/src/main/kotlin/io/github/gcbond/openhc/connection/stack/UsbSocketRunner.kt

其余与 353 相同。

### 修 352 的回归：同一条控制连接被交出去两次，第二次被当成「手机又连了一次」关掉（versionCode 353）

2026-12-18 13:52 之后的日志（v352）里，每次都是刚连上就多出一条
「手机又连了一次控制通道（这条监听已经用过），已关闭」，5 秒后「控制通道握手超时」。
三条会话（13:52:24、13:53:04、13:54:23）全都如此，而每条都只有一次握手、一条连接。

- **原因**：[UserSpaceStack] 在每次 tick、收到数据后都会把已建立的被动连接重新检查一遍，
  已经 `acceptTcp()` 交出去的连接又被排回 accept 队列——同一条连接被交两次。
  351 及以前第二次 `onAccepted` 被静默忽略，没人发现；352 把「重复连接」改成直接关掉，
  关掉的正是唯一那条控制连接。
- **修**（[UserSpaceStack] / [TcpConnection]）：交出去的连接记一笔 `acceptDelivered`，之后不再入队；
  `acceptTcp()` 同时把它从监听的待取队列里移走。加了回归测试「已 accept 的连接不会被再交一次」。
- **顺带**（[UsbSocketRunner]）：监听上已经有一条还开着的连接时又连进来一条，就关掉新来的并记一条，
  不拿它顶掉还在用的那一条——和内核版一致；顶掉的话旧连接的数据就送不到会话了。
- 352 的「收尾真的发给手机」在这份日志里没有一次走到投屏，**仍未在车上验证**。
  352 新增的「会话层诊断落盘」已生效：每条失败的会话都在日志里留下了上面那句原因。

其余与 352 相同。

[UserSpaceStack]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/net/stack/UserSpaceStack.kt
[TcpConnection]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/net/tcp/TcpConnection.kt

### 有线断开时把收尾真的发给手机；断开原因看得见（versionCode 352）

2026-12-18 的日志里，手机没锁屏也自己断了四次（每次都是手机先掐掉「设备控制连接」，约 30 秒后把投屏也拆掉），
断掉之后车机连着发了二十几次 carInfo 手机都不理，只能拔线重插。这一版改三件事：

- **收尾真的发出去**（[UsbSocketRunner]）：以前有线连接收尾时，车机只是把 USB 链路掐掉——投屏的 TEARDOWN、
  各条连接的 FIN 一个都没发，手机那边连接悬在半空，很可能正是它「拔线重插之前不再理会 carInfo」的原因。
  现在和内核版一样先请会话按协议收尾，协议线程停了之后发送线程还会把队列里剩下的包写完再退。
  **能不能让手机在不断线的情况下自己恢复，还得上车试**；能确定的是车机不再单方面掐链路。
- **断开原因落盘**：会话层和设备会话层的说明（哪条连接被手机掐掉、业务状态变化、手机又连了一次）原来只进 logcat，
  导出的日志里看不到——「手机为什么自己断」全靠它。现在落盘（一次连接最多 60 条）。
  「连接已关闭」的日志也带上是哪条业务（设备控制连接 / 视频连接 / 回控连接……），以前只有端口号。
- **手机重复连一条已经用过的监听时直接关掉并记一条**（[ReceiverSession]）：以前是接受下来却一直不理它，
  手机会白等到超时才放弃；内核版本来就是关掉，现在两边一致。

其余与 351 相同。

[UsbSocketRunner]: app/src/main/kotlin/io/github/gcbond/openhc/connection/stack/UsbSocketRunner.kt
[ReceiverSession]: core/session/src/main/kotlin/io/github/gcbond/openhc/core/session/ReceiverSession.kt

### 撤掉首页「声音被关掉」的提示；锁屏断开后早一点重连（versionCode 351）

- 车主不需要这条提示：首页不再因为设置里「把手机的声音放到车机上」关着而提醒。
- 自动重连的第一档 5 秒 → 3 秒：手机锁屏后会自己断掉 USB，车机这边只能等它重新枚举回普通状态（约 1.5 秒）
  再发 carInfo，早一点发能少等两秒；再早就容易被手机忽略，白等一整档。
- 其余与 350 相同。

### 撤掉「插 USB 蓝牙适配器」这条建议（versionCode 350）

车主不需要这条路：蓝牙起不来时的提示不再建议插适配器，「蓝牙诊断与采集」里也不再列 USB 设备。
「安卓蓝牙的底子」这一段保留，只用来说明无线为什么用不了。其余与 349 相同。

### 切后台回来不再干等 + 投屏层诊断落盘（versionCode 349）

针对车主的两条反馈做的：切回投屏后画面卡住不动，以及看不到手机为什么停了。

- **「蓝牙诊断与采集」加一段「安卓蓝牙的底子」**（[BluetoothDiagnostics]）：内核里有没有蓝牙设备
  （`/sys/class/bluetooth`）、内核配置里的 `CONFIG_BT*`（`/proc/config.gz`，解压后读）、已加载的内核模块、
  模块文件、名字带 bluetooth 的应用（有没有被停用）、开机脚本里的蓝牙服务、车机自带热点和 WiFi 直连能不能用。
  结论行直接说：内核里没有蓝牙设备时无线用不了。**只读，不动任何东西。**
- **画面窗口回来后补发一次 PLAY 请手机接着推流**：安卓 4.1～4.2 没有占位 Surface，切后台时解码器只能释放，
  回来后要等手机的下一个关键帧——2026-12-18 的日志里这一等就是 71 秒。现在窗口回来 3 秒还没等到关键帧，
  就补发一次 PLAY（最多 3 次、间隔 8 秒）。**只是请求**：手机不应答、或应答不是 200，都只记一条说明，
  原来的连接照旧（[HiSightReceiver.resumePlay]）。
- **投屏层的诊断落盘**：手机发来的 PAUSE / PLAY 触发、能力选择、码流断档这些说明原来只进 logcat，导出的日志里
  看不到——「手机为什么停了」全靠它。现在落盘（一次连接最多 80 条，免得网络差时把文件挤掉）。
- **首页提示声音被关掉**：设置里「把手机的声音放到车机上」关着时，首页给一条提示，点「打开声音」直接打开。
- **自动重试等手机切换的窗口 30 秒 → 45 秒**（12-09/12-10 的日志里有一批连接在这一步超时）。

[BluetoothDiagnostics]: app/src/main/kotlin/io/github/gcbond/openhc/wireless/BluetoothDiagnostics.kt
[HiSightReceiver.resumePlay]: core/hisight/src/main/kotlin/io/github/gcbond/openhc/core/hisight/HiSightReceiver.kt

### 蓝牙数据采集（versionCode 348）

把「蓝牙诊断」扩成一次完整的采集，目的只有一个：不再靠猜这台车机把蓝牙相关的东西放在哪儿。
**只写诊断日志，不改任何连接行为**（地址怎么选、无线能不能开始，和 v347 完全一样）。

- **每个地址来源逐个读一遍，并记下读不到的原因**（[DeviceInfo.probeAddressSources]）：
  原来只记「读到了什么」，现在分得清「没有这个属性」「有属性但值是空的」「文件不存在」「文件在但没权限读」
  「蓝牙服务没连上系统（`mService` 是空的）」——这几种情况对应的处理完全不同。蓝牙服务内部接口还会记下
  `mService` 到底是哪个类、调用有没有抛异常。
- **车机自己的蓝牙模块**：`hw.bt.dev` / `persist.bt.id` / `persist.bt.name` / `persist.bt.pin` /
  `persist.bt.connected` / `ro.bt.name` 这些属性，以及 `hw.bt.dev` 指向的设备节点在不在、能不能读写。
- **蓝牙相关的目录**：`/sys/class/bluetooth`、`/system/etc/bluetooth`，以及 `/dev` 里名字带 bt 的节点。
- **蓝牙相关的进程**（`ps`）、**系统里的蓝牙服务**（`service list`）、`dumpsys bluetooth_adapter`
  （多半没有权限，读不到就记一句）。命令跑不起来时记一行说明，不影响后面。
- **全部系统属性的原文**一并写进日志（原来只挑名字带 bt 的 40 行）。厂商自创的属性名猜不全，
  全文拿到手就不用再猜了。
- 没有安卓蓝牙适配器时也照常采集（原来直接结束）。

[BluetoothDiagnostics]: app/src/main/kotlin/io/github/gcbond/openhc/wireless/BluetoothDiagnostics.kt

### 针对比亚迪 MX9A0（安卓 4.2.2）车机的适配（versionCode 347）

车主发来车机「设置 → 版本」页（BYD AUTO MX9A0，安卓 4.2.2 / API 17，系统版本 V4.2.2.30.180127，
控制器 V3.0.26.180426，硬件 V173002-170602，桌面 V1.217.171215，蓝牙音乐 V0.3.171212）。对着这台车机
逐项核过之后做了下面几件事。**默认行为不变**：画质仍是「自动」（这台车机就是 1024×600）、自动帧率在
4.x 上仍封顶 30 帧、身份仍以安装包里的那份为准。

**1. 蓝牙这条线：安卓 4.2.2 没有 BLE——查过，没有要改的**
- 全工程搜过 BLE 相关接口（`BluetoothGatt` / `BluetoothLeAdvertiser` / `BluetoothLeScanner` / `startLeScan` /
  `android.bluetooth.le` / `FEATURE_BLUETOOTH_LE` / 清单里的 `android.hardware.bluetooth_le`）：
  **一处都没有**。BLE 广播那条路在 0.3.6-android4-v331 就删掉了；剩下的 `BluetoothManager`（API 18）
  在 [BluetoothStatus] 里按 `SDK_INT >= JELLY_BEAN_MR2` 判断，4.2.2 上退回 `BluetoothAdapter.getDefaultAdapter()`。
  无线走的是经典蓝牙 RFCOMM，和 BLE 无关。
- 顺带把全工程「API 17 之后才有的调用」过了一遍：解码器、音轨、WiFi 直连、VPN、USB、网络这些模块的
  新接口都有版本判断或反射兜底，没有会在 4.2.2 上抛 `NoSuchMethodError` / `NoClassDefFoundError` 的调用。
  （`app` / `platform` 两个模块没接 animalsniffer 的 API-16 签名检查，靠的是手写的版本判断——这次是人工核对的。）

**2. 读不到蓝牙地址：新增不依赖蓝牙服务的来源**
- 这台车机的安卓蓝牙由另一个模块管（手机放歌走的就是那个模块），安卓这层的蓝牙**永远停在「关着」**，
  所以原来那些靠蓝牙服务的来源（内部接口、公开 `getAddress()`）一个都读不到。新增：
  - `ro.bt.bdaddr_path` 指向的文件（AOSP 从 4.x 起的约定，飞思卡尔、高通一类老方案商普遍在用）；
  - 几个通用地址文件（`/data/misc/bluedroid/bdaddr`、`/data/misc/bluetooth/bdaddr`、`/persist/bdaddr.txt`、
    `/persist/bluetooth/.bdaddr`、`/efs/bluetooth/bt_addr`）；
  - 比亚迪一类车机和老方案商常见的属性名（`persist.bt.macaddr`、`persist.bt.addr`、`persist.bt.bdaddr`、
    `persist.sys.bt.macaddr`、`hw.bt.mac`、`ro.boot.bt.mac`）和 Settings 里的几个键（`bt_mac`、`bluetooth_mac`、
    `bdaddr`、`bd_addr`）。
  读文件全程吞异常，没有文件或没权限就跳过（[BluetoothAddressPolicy]、[DeviceInfo]）。
- **蓝牙诊断在蓝牙关着时也照读这些来源**（原来关着就整段跳过）；只有公开接口的 `address` 在安卓 6 以前
  关着时读不到，那一项才跳过。结论里补了一句实话：就算读到了地址，无线也用不了——无线要求安卓这层蓝牙
  开着并接受手机的连接（[BluetoothDiagnostics]）。
- 设置页「自动读取本机蓝牙地址」改成**先直接读一遍，一个能用的都没有才试着打开蓝牙再读第二遍**：
  地址写在属性或文件里的车机不用再白等 6 秒（[MainActivity]）。

**3. 设备信息卡**
- 设置页「诊断」新增**设备信息**：品牌 / 型号、安卓版本与系统版本号、系统指纹、CPU 与内存、屏幕、
  系统清单里的 H.264 解码器、**系统声明的 H.264 解码能力**（读 `/system/etc/media_codecs*.xml`，列出每个
  H.264 解码器写的尺寸和帧率）、以及**名字像版本号的系统属性**（车机「设置 → 版本」里那几行多半就写在
  这些属性里）。每次启动自动写一遍进诊断日志，也可以在设置页点开看（[DeviceProfile]）。
- 解码器能力**只记不改**：4.x 上查不到解码器能力，自动帧率按 30 帧封顶是这台车机实测出来的行为
  （压到 30 帧明显跟手），清单里声明的数值只用来对照，不参与任何决策。

**4. 这台车机上确认无需改动的项**
- 分辨率：「自动」就是屏幕实际尺寸 1024×600，和车机一致；v346 新增的档位里有 1024x600 可选，默认不变。
- 帧率：4.x 查不到解码器能力 → 自动帧率封顶 30（[DisplayPlan]），不变。
- 声音：4.2.2 走老式 `AudioTrack` 构造（没有低延迟输出、没有时间戳和欠载计数，日志里这几项本来就缺），
  有线的额外缓冲 650 ms 和突发上限 2500 ms 是按这台车机实测调的，不变。

[BluetoothStatus]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/bluetooth/BluetoothStatus.kt
[BluetoothAddressPolicy]: app/src/main/kotlin/io/github/gcbond/openhc/connection/BluetoothAddressPolicy.kt
[DeviceInfo]: app/src/main/kotlin/io/github/gcbond/openhc/connection/DeviceInfo.kt
[BluetoothDiagnostics]: app/src/main/kotlin/io/github/gcbond/openhc/wireless/BluetoothDiagnostics.kt
[DeviceProfile]: app/src/main/kotlin/io/github/gcbond/openhc/connection/DeviceProfile.kt
[DisplayPlan]: app/src/main/kotlin/io/github/gcbond/openhc/connection/DisplayPlan.kt
[MainActivity]: app/src/main/kotlin/io/github/gcbond/openhc/MainActivity.kt

### 诊断黑匣子、画质档位、身份备份等六项补强（versionCode 346）

按「先让问题看得见、再谈体验」的顺序做的六件事。**默认行为全部不变**：画质仍是「自动」（屏幕实际尺寸）、
主题仍是车主在顶栏选的那套、身份仍以安装包里的那份为准。

**1. 诊断黑匣子**
- 闪退堆栈除了写私有目录的诊断日志，还**额外落一份到 `/sdcard/OpenHC/openhc-crash-<时间>.log`**（保留最近
  5 份）。原因：闪退之后进程没了，应用起不来，界面上的「导出日志」点不了，而私有目录车主用文件管理器进不去。
  写外置存储全程吞异常，写不了就当没有这回事（[CrashHandler]）。
- 界面生命周期（onStart / onResume / onPause / onStop / onDestroy，连同当时投屏视图在不在窗口上）和投屏
  Surface 的创建 / 尺寸变化 / 销毁、投屏视图挂上 / 离开窗口、解码器绑定 / 解绑都写进诊断日志（[MainActivity]、
  [ProjectionView]）。排查「画面突然没了」时能直接看出是哪一步离开前台的。
- 声音每半分钟记一行各路的**周期快照**（队列、延迟、丢帧、放空、音轨欠载）。原来只在每 500 包时记一行，
  手机一停送就没有新行，日志上只看得到最后一行的数字（[AudioOutput]）。

**2. 视频停流监测（只记日志，不自救）**
- 新增 [VideoStallWatch]：手机超过 15 秒不再送新帧时，在诊断日志里留下「手机已 N 秒没有送来新画面」
  （之后每 15 秒一行，一次停送最多 3 行）。解码器自己的卡死判断只在「有帧送进去却不出帧」时生效，
  手机根本不发帧时它什么都不做。
- **没有做「请求关键帧」和「重启解码器」**：协议里没有「请马上发关键帧」的消息，车机没法让手机重新出帧；
  这时重启解码器只会更糟——解码器要等下一个关键帧才能重建，手机不发帧就一直黑屏，比停在最后一帧还难看。
  解码器自己卡死（收了帧不出帧）已经有 3 秒自愈并重建解码器。画面本来就不动时手机也不发帧，所以这不算故障，
  不弹提示。

**3. 画质档位**
- 设置页「画面」里新增**分辨率**：自动（默认，屏幕实际尺寸）/ 1920x1080 / 1280x720 / 1024x600 / 800x480。
  选小一档时手机按更小的画布编码、车机把画面放大到整屏，解码压力和码率都更小，老车机更跟手；代价是画面没有
  原生分辨率细。有线、无线、接收端的发现服务都读这一项。中转模式下本机不解码，这一行和帧率、清晰度一样不显示。

**4. 配对身份备份**
- 设置页「诊断」里新增**导出配对身份 / 导入配对身份**：导出写到
  `/sdcard/OpenHC/openhc-identity-backup.json`，导入时先校验、校验通过才写进应用私有目录的覆盖文件，
  之后 [IdentityLoader] 优先用它（没导入过就照常用安装包里的那份）。界面文案写明**备份文件里有配对密钥、
  别发给别人**。

**5. VPN 授权引导**
- 连接日志里的「VPN 授权」从「有 / 无」两态改成三态：已授权 / 车主还没同意 / 系统不让用（带原因）。
- 设置页「连接方式」新增 **VPN 授权**一行：显示当前状态，带「去授权」按钮直接拉起系统授权框。
  没授权时有线连接会自动降级到用户态协议栈（更费 CPU，老车机更容易卡）；同意一次就一直有效。

**6. 小体验**
- 设置页新增**主题跟随时间**（默认关）：开了之后早上 6 点到晚上 6 点用浅色、其余深色；回到前台时跨过 6 点 /
  18 点会自动换；在顶栏手动点太阳 / 月亮会关掉这个开关（手动选的优先）。
- 大按钮和设置行右侧的小按钮最小高度 48dp（安卓推荐的触控高度），1024x600 的车机屏更好按。
- 首次发现「把手机的声音放到车机上」被关着时提醒一次（只在车主自己从桌面打开应用时提醒，插线拉起、
  开机自动打开时不弹，免得挡住正在进行的连接）。

[CrashHandler]: app/src/main/kotlin/io/github/gcbond/openhc/settings/CrashHandler.kt
[MainActivity]: app/src/main/kotlin/io/github/gcbond/openhc/MainActivity.kt
[ProjectionView]: app/src/main/kotlin/io/github/gcbond/openhc/projection/ProjectionView.kt
[AudioOutput]: app/src/main/kotlin/io/github/gcbond/openhc/audio/AudioOutput.kt
[VideoStallWatch]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/media/VideoStallWatch.kt
[IdentityLoader]: app/src/main/kotlin/io/github/gcbond/openhc/IdentityLoader.kt

### 合并上游 0.3.9：中转模式（versionCode 345）

上游 android4 分支在 2026-12-15 发了 0.3.9（versionCode 325），整版只做一件事：**中转模式**。本版把它
合并进来（上游 325 相对我们基线 324 只动 16 个文件，全部是这套功能），同时保留本分支 v329～v344 的
全部改动——自动重连、蓝牙自动打开、蓝牙诊断、声音停送自救、首页增量渲染、诊断日志时间戳修复都在。

**中转模式是什么**：一台安卓设备当中转端，照常连手机 HiCar，但**本机不解码、不放音**，把 H.264 画面和
声音经 TCP 转发给另一台安卓设备（接收端）显示播放，触摸和按键从接收端回传。端口固定：39100 画面、
39101 声音、39102 控制。设置页多一项「运行模式：车机 / 中转 / 接收」，**默认仍是「车机」，原来的单机
投屏一点不变**。

- 中转端首页：原来放有线卡片的位置换成「接收端列表 + 扫描」，勾选一台接收设备后才能开始连接；
  中转中本机不显示画面，只给「中转中 + 停止」。
- 接收端首页：镜像中转端的标题/步骤/错误和二维码，可以远程点「无线连接 / 快速回连 / 停止」。
- 有线中转：两端接同一网段即可；手机开「USB 共享网络」时两端会落到同一网段。应用没有系统权限自动开
  USB 共享，只能尝试一次并引导去系统设置里手动开。
- 已知限制（上游写明）：接收端到中转端的麦克风回传没做；接收端画质取决于它自己的硬件解码能力。

**它不解决什么**：这台车机现在的问题（手机端主动结束投屏、声音停送）出在手机侧，中转端仍然是一个
普通应用在跟手机说话，所以这两件事中转模式帮不上。v343 的声音自救仍然要上车验证。

### 诊断日志时间戳错乱（versionCode 344）

v343 实车日志里出现 `18:22:021.240`、`19:55:015.469` 这种**秒被写成三位**的怪行。原因是
[DiagnosticLog] 的 `writeLine()` 在锁**外**调用共享的 `SimpleDateFormat.format()`，而协议、音频、
焦点、界面几个线程会同时往里写日志；`SimpleDateFormat` 不是线程安全的，并发 format 就把秒挤乱了。
这只影响日志的时间可读性，**不是投屏断连的原因**。

修复：`format()` 挪进 `synchronized(lock)` 锁内（与文件写入同一把锁，时间戳和行内容作为一个整体写出）；
导出文件名用的 `nameFormat.format()` 也一并加锁。没有引入新锁或 `java.time`（要兼容 Android 4.2.2）。

[DiagnosticLog]: app/src/main/kotlin/io/github/gcbond/openhc/settings/DiagnosticLog.kt

### 声音停送：自动重发 SETUP 自救（versionCode 343）

复核 v342 那份日志，**推翻「手机端 HiCar 卡死」的结论**：两次停送之后，手机都在**照常发焦点消息**
（17:56:47～17:57、18:15～18:16 音乐要长期焦点、导航播报要短暂压低焦点），还照常报来电状态；
而车机这边**从没让它暂停过**——整场没有一条「告诉手机：LOST/DUCK」的记录。真相是：手机要着焦点、
却一包音频都不再来，画面/触摸/连接全程正常。也就是说手机把音频输出切去了别处（本机/蓝牙），或它的
推流通道僵住了；至于是哪种，车机无法断定，但可以**主动自救**，而不是只弹提示：

- **自动重发音频 SETUP**（[SpeakerSession.retrySetup] + 贯穿 DmsdpSession / ReceiverSession /
  WirelessRunnerBridge 到 [AudioOutput] 的 `retryAudio` 链路）：复用「手机重复触发数据会话时重发
  SETUP」的既有流程，让手机重新应答、把推流通道重新拉起来。手机若只是推流僵住，往往这样就能恢复。
- **分级节奏**（[AudioStallWatch] 升级）：沉默满 20 秒起每隔 20 秒自动重发一次，最多 3 次；能自己
  恢复就不打扰用户，重发过还没恢复（40 秒）才弹提示，每次沉默只提示一次。声音一回来，重发计数和
  提示全部复位。有线、无线都接上这条自救链路。
- **提示文案加关键一问**：「手机是不是在自己响」——手机在响＝音频被切回手机本机，在手机上切回
  HiCar 即可；手机也不响＝推流通道问题，暂停重播或重启手机。这一句能直接区分两种根因。

自救是否对这台手机有效，要上车验证：成了，日志会有「停送自救：重发 SETUP」之后紧跟着声音包回来；
没成，同一行日志之后依旧安静，那就按提示在手机上处理。

[SpeakerSession.retrySetup]: core/dmsdp/src/main/kotlin/io/github/gcbond/openhc/core/dmsdp/SpeakerSession.kt
[AudioOutput]: app/src/main/kotlin/io/github/gcbond/openhc/audio/AudioOutput.kt
[AudioStallWatch]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/media/AudioStallWatch.kt

### 连接中途声音全没了：停送监测 + 提示（versionCode 342）

2026-12-09 18 点实车日志：音乐开播几分钟后导航和音乐全部
不出声、来电铃声也没有，画面却一直流畅。车机侧完全正常——视频 27 分钟零丢帧、没有任何协议错误，
播放器只是「缓冲放空后等待」；手机端 HiCar 的声音管道在两次会话各停送一次（17:56:31、18:13:33，
第二次停送瞬间手机还在请求长期媒体焦点），之后整场再没有发来一个音频包。两次停送都发生在车主停用
手机约 1 分钟后。当时推测是「手机端卡死、车机修不了」——**这个结论在 v343 复核时被推翻**（停送后手机
仍在照常发焦点消息，车机也从没让它暂停过），真正的自救手段见 v343。本版先做两件事：

- **停送监测**（[AudioStallWatch] + [AudioOutput]）：手机还拿着媒体/导航焦点（没放弃）、却连续
  20 秒收不到新的声音包时，弹一次提示教车主在手机上恢复（暂停重播 → 关掉 HiCar 重连 → 重启
  手机），同时写一行诊断日志。用户自己暂停声音（手机放弃焦点）不会误报；每次沉默只提示一次。
- **「等待手机切换」提示补恢复步骤**（[hint_phone_switch_slow]）：先点亮手机屏幕、打开 HiCar
  应用再拔插数据线；多次没反应就重启手机（对应日志末段手机 HiCar 卡死、重连全部不切换）。

[AudioStallWatch]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/media/AudioStallWatch.kt
[AudioOutput]: app/src/main/kotlin/io/github/gcbond/openhc/audio/AudioOutput.kt
[hint_phone_switch_slow]: app/src/main/res/values/strings.xml

### 手机主动结束投屏：断开后的引导 + 蓝牙提示修正（versionCode 341）

v340 诊断日志（2026-12-09 13:04）里，手机在数据一切正常时主动发来 RTSP TEARDOWN 结束投屏，
随后 2 分多钟里对车机的重连请求一律不切换 USB（手机处于锁屏/省电状态）。画面、声音直到断开前
一刻都在正常送达——不是网络问题，是手机系统在锁屏后按省电策略停掉了 HiCar 投屏。业界普遍现象，
手机侧把 HiCar 的后台权限放开即可解决。本版：

- **断开后的提示改成可操作说明**（[hint_replug_unplug]）：点明「手机锁屏/省电」这个最常见原因，
  引导点亮解锁手机、把 HiCar 设为允许后台活动、关闭省电模式；自动重连照旧反复重试。
- **修掉蓝牙自检里的误导提示**：原来建议「去蓝牙音乐里连一次手机把蓝牙唤醒」——实测比亚迪车机的
  安卓蓝牙由独立模块管理，怎么唤醒都不会打开（v340 诊断日志）。现在如实说明这种车机无线用不了、
  数据线不受影响。
- 诊断工具的结论与自检提示同步更新（[RfcommListeners]）。

[hint_replug_unplug]: app/src/main/res/values/strings.xml
[RfcommListeners]: platform/src/main/kotlin/io/github/gcbond/openhc/platform/bluetooth/RfcommListeners.kt

### 蓝牙诊断工具（versionCode 340）

339 之后车机蓝牙仍然全程关着、各来源读不到地址，只靠用户描述很难判断无线到底卡在哪一步。
设置 → 诊断里的「蓝牙自检」升级为「蓝牙诊断」（[BluetoothDiagnostics]）：

- **一键查全套**：车机型号/安卓版本、蓝牙名称与初始状态、尝试直接打开蓝牙的过程（每 150ms 记一次
  状态变化时间线，最多 6 秒）、全部地址候选（含不可用标记与来源名）、安卓这层蓝牙里的已配对设备、
  名字像蓝牙的系统属性（getprop）、原有的 RFCOMM 监听自检。
- **结果双通道**：逐行写进诊断日志（标签 `OpenHC-BtDiag`），同时弹窗直接显示；车主只要点一次，
  然后把「诊断 → 导出日志」的文件发回来即可离线判断，不用再在车上反复试。
- **结论行**：按「蓝牙能不能开、地址读没读到」给出下一步（打不开 → 多半由另一个模块管理、
  无线用不了；能开但读不到地址 → 候选里挑或对照「关于本机」手填）。
- 运行期间显示不可取消的进度框；整个诊断最多十几秒，跑在后台线程，不卡界面。

[BluetoothDiagnostics]: app/src/main/kotlin/io/github/gcbond/openhc/wireless/BluetoothDiagnostics.kt

### 蓝牙地址自动获取（versionCode 339）

实车日志（2026-12-09 12:00～12:44）显示车机安卓层蓝牙一直「关着」，所有来源（蓝牙服务内部接口、
芯片节点、属性、Settings、适配器接口、全量 getprop 扫描）都读不到地址。车主手机虽然一直连着车机的
蓝牙放歌，但那多半是车机自己的另一个蓝牙模块，不是安卓这层。无线投屏要用安卓这层的蓝牙，所以：

- **首页「打开蓝牙」不再卡住**：原来拉起系统的「打开蓝牙」确认框（`ACTION_REQUEST_ENABLE`），
  老车机上这个框经常一直转圈不响应。现在安卓 12 及以前直接调系统开关（清单里的 BLUETOOTH_ADMIN
  安装即授予，不用授权、不弹框），最多等 6 秒，成功/失败都用提示告知；安卓 13 起系统不允许直接开，
  仍走系统框。
- **开始无线连接时自动打开蓝牙**：车机蓝牙关着就先后台打开（最多 6 秒）再继续，不用先手动开；
  打不开时由无线调度照常给出「蓝牙关着、建议用数据线」的提示，原因写进日志。
- **设置页「自动读取本机蓝牙地址」先自动开蓝牙再读**：以前蓝牙关着时各来源全空、只能手填；
  现在先直接把蓝牙打开再逐个来源读，读到候选值仍按原来的方式列出来让车主对照勾选（读到的值不一定对，
  这条防线保留）。顺带把读取挪到后台线程，不再卡界面。
- 打不开蓝牙时的文案如实说明：车机的蓝牙可能由另一个模块管理（手机可能正连着那个模块放歌），
  无线连接用不了，数据线和蓝牙音乐都不受影响。

### 音乐不再因导航播报中断 + 重连更快（versionCode 338）

实车日志（2026-12-09 12:28～12:36，v337 实测约 6 分钟）里音乐每次「断一下」都发生在导航播报前后：
手机在播报时把媒体供数暂停约 1 秒（12:31:48 / 12:31:50 / 12:31:52 三次放空，各 0.7～1.2 秒），
播报结束后又以约 2 倍速补发，补发量顶穿缓冲上限，12:32:08～12:32:10 连续「积压超限丢掉旧数据」
共 2.3 秒（110336 帧）。断点与焦点事件同刻，与我们这边的焦点实现无关；是手机在「多声道分流」
模式下的固定行为（导航单独一路、播报时暂停媒体）。另有一次 4.3 秒静音发生在音乐刚开播时，
是手机 HiCar 音频初始化，一次性。

- **多声道分流默认关**（设置 → 声音 → 调试开关里可改回开）：关着时向手机声明「所有声音混在
  媒体一路」，手机把导航混进音乐自己压低音量，**不再暂停媒体**——从根上消除播报断音。
  开着时手机把导航拆到单独一路并暂停媒体，播报时音乐必然停约 1 秒。想要导航走车机导航声道
  或车机有单独导航喇叭时可重新打开。
- **4.x 有线垫底 350→650ms**（起播门槛约 730ms）：即使手机因为别的原因停顿 0.5～1 秒
  （切后台、系统提示音），多半也能扛过去；配合原有的放空自适应加厚（最多再 +400ms）。
  代价是看视频时音画差约 0.7～1.1 秒（音乐场景优先，与上版方向一致）。
- **媒体突发上限加宽 2.5 秒**（仅 4.x 有线纯听音乐时；播视频不加）：手机暂停后「一口气补发」
  的整段数据不再从最旧丢掉一大截，全部播出来，延迟由稳态削峰慢慢压回；听感是不断音。
- **自动重连更快**：重试间隔表 8/15/30/45/60 秒 → 5/10/20/30 秒，用完固定每 30 秒一直试
  （上版为 60 秒）。配合 337 的提前重试，手机端 HiCar 恢复后最迟半分钟就能自动连上，全程免手动。

### 断线自动重连不再放弃 + 启动不再黑屏（versionCode 337）

实车日志（2026-12-09，约 12 分钟）里断开三次，全部是手机端主动结束：两次 USB 网卡直接消失
（12:04:56、12:05:19，后一次前奏是发帧失败），一次是手机对数据连接发 RST、30 秒后整会话
PEER_TEARDOWN（12:11:16 起）。日志里没有任何虚拟 Modem / 通话活动，与上版合并的通话功能无关。
自动重连每次都启动过：三次断开后都自动重发了 carInfo 并重新连上（第 2、3 次连上过，第 4 次手机
30 秒不切换判 PHONE_DID_NOT_SWITCH）。车主感觉「不会自己连」的原因是：旧版最多重试 5 次
（8/15/30/45/60 秒），最后一次失败后 15 秒的重试还没到期就导出了日志，且等待期间标题写着
「请拔线后重插」，看起来像要人工介入。

- **持久自动重连**：重试间隔表（8/15/30/45/60 秒）用完后固定每 60 秒一直试，不再放弃，
  直到用户点「停止」。等待期间手机重新出现（USB 接入）时立刻提前重试；距上次会话结束不足
  3 秒的接入先不抢（避开手机自己的收尾动作）。
- **文案**：等重插阶段的标题「请拔线后重插」→「连接已断开」；说明改为「会自动反复重试，
  不用管它；想马上重连可拔线等 5 秒以上再插回，或点『立即重试』」。

### 启动黑屏修复

冷启动时主题窗口背景是纯黑（`@android:color/black`），而 Dalvik（安卓 4.2.2）+ MultiDex 的
冷启动要几秒，这段时间屏幕上什么都没有，看起来像死机。

- 启动窗口改成品牌画面：深色背景（#0D1117，与界面深色底一致）+ 居中应用图标。
  用分层 drawable + `<bitmap android:gravity="center">`，安卓 4.1 起都居中显示（layer-list
  条目上的 `android:gravity` 是 API 23 才有的，没有用）。图标是独立的 PNG（drawable-nodpi），
  不会命中 API 21 才有的 vector 目录。
- 日志加两行启动计时：「界面已创建（自进程启动 X ms）」「首帧已绘制（自进程启动 X ms）」，
  下次日志可直接确认黑屏时间是花在进程启动还是界面绘制。

### 合并上游 android4 0.3.7（322）/ 0.3.8（323、324）：通话音频、小艺音量、音量键、快速回连清号

上游 android4 分支在我们这一版（321）之后又发了 322（通话音频）、323/324（三处修正 + 无线录音权限），
本次把它们全部合并进来（versionCode 336，versionName 0.3.8-android4）。

- **车机侧通话音频（虚拟 Modem，322）**：以前 HiCar 电话的声音始终留在手机本体。手机判定「车机能不能接
  通话音频」只看服务声明里有没有 256（`virmodemmic1`）和 512（`virmodemspeaker1`），两个都在才把通话
  声音挪到车机。本版补齐了：服务声明成对声明 256/512（`DeviceMessageHandler`、`DmsdpConfig.VirtualModem`，
  跟随麦克风开关）；手机的 virtualModem 能力询问（module 1 / type 523）应答 `errorCode=100000`；新增
  `VirtualModemSession` 双方向数据会话（下行 UDP 复用 `AudioDepacketizer` 拆包走通话音轨；上行回完
  SETUP 的 200 就开始送，目标端口取手机 `client_port` 逐包指定，`SocketRunner` / `UsbSocketRunner`
  补 `SendDatagramTo`）；`ReceiverSession.sendMicAudio` 在通话推流时不再要求媒体麦克风 TCP 连接存在
  （之前这里把所有通话上行声音静默丢掉）；`Codec` 统一按手机 `paraValue` 解析（0=AAC、1=PCM），
  `OPTIONS` 头按 `compressedFlag` 输出。**已知限制（上游同）：有线路径的 `sendDatagramTo` 未经真机验证。**
- **通话中车机音量键（323）**：通话那一路在 `STREAM_VOICE_CALL` 上，而车机以为在放媒体，音量键只调
  `STREAM_MUSIC`。现在通话声音在响（手机报通话状态或通话音轨在响，任一成立）时，前台窗口接住音量键
  改调 `STREAM_VOICE_CALL` 并弹音量条（`CallVolumeGate` / `CallVolumeKeys` + `MainActivity`）。
- **小艺回答声音偏小（324）**：根因是我们自己把媒体压到了三成——鸿蒙 4.2 把助手的声音混在媒体流里
  （不分流），「助手在用就压低媒体」等于压助手自己。现在只在助手的声音确实另有单独一路时才压低媒体；
  不分流的手机不再压。同时低版本（安卓 7.x 及以下）助手的音轨用途从 `USAGE_ASSISTANCE_SONIFICATION`
  （被映射成 `STREAM_SYSTEM`）退回 `USAGE_MEDIA`，跟音乐同一个音量档。状态在每次设备会话结束时清零。
- **快速回连清号（323）**：记住的控制通道号连上了却没走通握手就被手机关掉/出错/超时（撞上 PBAP/MAP
  这类系统服务通道），现在发 `RememberedChannelStale` 让调用方清号，下次回连不再先在这个错号上白撞、
  手机也不再白弹一次授权框；逐通道扫描时撞上系统服务通道被拒，不再结束整轮扫描，只放弃当前通道继续试。
- **无线连接补申请录音权限（324）**：无线路径以前从不申请录音权限，全新安装后不声明车机麦克风、连带
  虚拟 Modem 也不声明，通话声音全留在手机上。现在开始前补问一次（被拒不影响连接）。
- 本机（MX9A0 有线玩法）合并后不受影响：虚拟 Modem 跟随麦克风开关，默认不声明；音量键只在上面的
  条件成立时接住；自动重连、切换放弃判定的本地改动原样保留。

### 手机放弃切换时立即收手，约 8 秒后自动重发（不再干等 90 秒）

v334 实车日志（2 分 44 秒，6 次连接）里，手机两次收到 carInfo 后断开、一两秒后又以普通状态回来
（切换没做成，HiCar 那头放弃了），应用却要干等到 90 秒切换上限，车主等不及只能点「停止」。
现在等切换时盯两种「等也没用」：

- 手机离开过、又退回普通状态并稳住 3 秒（正常切换回来时已经是 USB 网卡，不会误判）：立即结束这次
  连接，界面照常提示，自动重连约 8 秒后再发一次 carInfo。
- 手机连续不在 5 秒以上：照旧立即结束并重新等插线（这段离开算作已拔线重插）。

v334 的自动重连在日志里已验证有效：17:03:01 USB 网卡消失 → 8 秒后自动重发 carInfo →
17:03:14 免码回连成功恢复投屏，全程约 13 秒（含一次 USB 授权点按）。

### 断线自动重连：手机那头结束会话后不用拔线、不用点按钮

实车日志（v332，约 18 分钟，6 次连接）里所有断开都是手机那头先断的：3 次 USB 网卡直接从总线上消失
（手机端 USB 会话被终结），2 次手机先发 RST 再断开控制连接，1 次手机收到连接请求后 90 秒没切换
（手机忙/锁屏）。这些短时间内反复出现，每次都要车主自己发现画面没了、再去点「立即重试」或拔线——
其中一次（手机没切换）应用按老规则干等了 3 分多钟。

- **自动重连**（`ConnectionController`）：发过 carInfo 的会话被意外结束后，只要手机还插在车上
  （普通状态），按 8/15/30/45/60 秒的节奏自动再发 carInfo，最多 5 次。拔线重插的路子照旧保留
  （手机真被拔走时闸门轮询自己会开始新的连接，自动重试让位）；用户点「停止」后不再自动重连。
  连续 5 次连不上就停下，界面提示仍可拔线等 5 秒或点「立即重试」。
- **自动重试等切换的上限 90→30 秒**：自动重试时手机已经配对过，正常 1～4 秒就切过来，等满 90 秒
  只会拖慢下一档重试。
- **重试次数在连接稳定跑过 60 秒后清零**：正常用了一路的会话再断线，仍从最短的 8 秒间隔开始重试。
- 拔线重插阶段的主提示与通知文案随之更新（不再让人以为必须拔线才能恢复）。

### 治音乐卡顿/断流：放空自适应加厚缓冲 + 协议线程提优先级 + 视频送帧队列加倍

实车日志（v332，4.2.2 有线，投屏听音乐）里，2 分钟内音乐「缓冲放空、暂停重攒」16 次、突发超限丢数据
累计约 6 秒：手机在一个劲切屏幕（开应用、切页面）时，声音数据成段断 300～500ms、随后一次性补发，
固定的垫底缓冲两头都扛不住，听起来就是不断断流；同一时段的视频送帧队列（8 帧）反复塞满、整队作废
等关键帧，画面一阵一阵「卡住不动」。

- **老车机有线垫底 250→350ms**（`AudioOutput.LEGACY_WIRED_CUSHION_MILLIS`）：v332 日志证明 250ms
  不够（2 分钟仍放空 16 次）。
- **放空自适应加厚**（`AudioPlayer.growAfterStarve` + `AudioJitterQueue.widen`）：短时间内接连放空
  说明供数在成段断，每放空一次把起播门槛、削峰目标、上限一起加 200ms，最多加 400ms——断过一次就更难
  断第二次，追平 4.2.2 车机上 300～500ms 的供数停顿（实车日志里音频断供最长约 0.45 秒）。孤立的放空
  （多半是用户暂停播放）不加厚；通话不加（对方的话晚半秒就是事故）。加厚只影响之后，不重建音轨、
  不打断正在放的声音。
- **用户态协议栈的接收线程、协议线程提优先级**（`UsbSocketRunner`）：以前按普通优先级跑，界面重绘、
  视频解码一挤，音频包就迟到 100～300ms；现在接收线程按显示级（`THREAD_PRIORITY_DISPLAY`）、协议线程按
  音频级（`THREAD_PRIORITY_AUDIO`），切屏幕时声音数据也能按时进缓冲。
- **视频送帧队列 8→16 帧**（`VideoDecoder.Options.maxQueuedFrames`）：手机切屏幕会一口气补发一批帧，
  旧的 8 帧队列约 300ms 就满，满了整队作废、等下一个关键帧（最长约 2 秒）——画面看着就是卡住不动。
  翻倍给解码线程多约半秒腾挪，绝大多数突发不再触发等关键帧。

看视频时音画会差约 0.4～0.8 秒（缓冲加厚的代价）：这条链路优先保「音乐不断」，与 v332 的方向一致。
装好后建议同场景（边听歌边切手机屏幕）再导一份诊断日志对比：放空次数、突发超限丢的数据应明显减少，
「送帧队列满了」应基本消失。

### 连接时少点「允许」：「插线时不再弹窗」改为默认开

- **问题**：设置里早有「插线时不再弹窗」这个开关（USB 设备过滤器别名），但默认关着。关着时系统的 USB
  授权框里没有「默认使用」勾选框，而安卓的 USB 授权只对本次插入有效——手机连接时会从普通状态重新枚举成
  USB 网卡，算两台设备，所以每次连接都要点两次「确定」，来回折腾。
- **改动**：该开关改为默认开（清单里 `UsbAttachAlias` 默认启用）。第一次插手机时，系统框里会出现
  「默认使用」（有的车机写作「默认情况下用于该 USB 设备」）：勾上并确定一次，手机切换成 USB 网卡后
  系统还会再弹一次，同样勾上。之后插上这部手机就自动打开 OpenHC 并连接，不再弹任何授权框。
  「默认使用」按设备记，换手机要重新勾一次；卸载重装或换手机后也要重新勾。
- 设置里的开关保留：不想让插线自动打开 OpenHC 的车主仍可关掉（关掉后回到每次手点授权的老样子）。
- VPN 授权不受影响：默认「自动」方式走用户态协议栈，不建 TUN、不弹 VPN 授权框；只有设置里选了
  「总是 TUN」才需要授权一次（授权本身是持久的，同意过就不再问）。

### 删除 BLE 广播被动回连与补配对；首页改为分区增量渲染

- **删掉「BLE 广播被动回连」**（`BleBeacon`、`BeaconGattServer`、`ReconnectBeacon`、
  `ReconnectBeaconMachine`，以及 `core:nearby` 的 `BleAdvertisement`、`NearbyGatt`、`NearbyGattResponder`
  和 `BLUETOOTH_ADVERTISE` 权限）：这台 4.2.2 车机不支持 BLE 广播，文档里早已写明不再自动进入，代码里
  「自动连接手机」却还留着能选到它的模式项和等待机器。现在自动连接只剩「车机主动拨号（车机客户端模式）」
  和「关闭」两种；旧设置文件里存的 `AUTO`/`BEACON` 读到即按车机客户端模式算，不会失效。
- **删掉「补全手机蓝牙配对」**（`LePairing`、`LePairingSession`、`LePairingPeripheral` 与设置页对话框、
  调试项、相关字符串）：同属 BLE 路线，这台车机用不上。
- **首页分区增量渲染**（`HomeView`）：以前每次状态变化都 `removeAllViews` 整页重建；现在页面固定分五个区
  （顶栏、身份提示、横幅、卡片、页脚），每次只重建内容真的变了的区（横幅、卡片按状态签名比较），
  只有页面尺寸或深浅色变了才整页重建。连接过程中二维码和按钮不再反复重挂，滚动位置也不再抖。

### 4.2.2 车机性能优化：投屏页复用、重画合并、二维码缓存、启动诊断挪后台

- **投屏页不再反复重建**（`MainActivity.showProjection`）：以前每次状态变化都新建一个 `FrameLayout` 再把
  `ProjectionView`（`SurfaceView`）挂进去，开始投屏时解码器创建、会话状态、画面尺寸连着来好几份，
  Surface 就被反复销毁重建——黑闪、白解一段码、界面线程白忙。现在投屏页的容器和「等待画面 / 解码器问题」
  提示条只建一次，状态变化只更新画面尺寸、解码器、提示文字；只有从别的页面进入投屏时才重新挂 SurfaceView。
- **同一轮里的多次状态变化合并成一次重画**（`MainActivity.scheduleRender`）：六路状态订阅都走
  `root.post`，一轮消息里只重画一次（首页这类整页重建的页面受益最大）。
- **二维码按内容缓存**（`HomeView.qrBitmap`）：内容与边长不变就复用上一张，不再每次重画首页都跑一遍
  QR 编码和像素填充。
- **启动时的蓝牙环境诊断挪到后台线程**（`OpenHcApp.logBluetoothEnvironment`）：该诊断要起
  `getprop` 进程、读系统节点并反射蓝牙服务，以前在 `onCreate`（主线程）同步跑，读不到地址的车机上
  冷启动会白白多等一段。现在放后台线程写日志，顺便把「翻全部属性」的结果预热好，设置页第一次
  「自动读取」也不卡。

### 配对不再丢：老系统信任库外部备份 + 沿用配对时的本机身份

车主的反馈：每次断开重连都要先去手机里删掉旧连接再重新配对。实车日志（v326）里每次会话开头都是
「已配对手机 0 台」，配对记录根本没留下来，原因有两个：

- **装新版本时应用数据被清**（重装 APK 会清掉应用私有目录）。现在安卓 4.3 及以前的系统上
  （卸载不删 `Android/data/<包名>`，这台 4.2.2 车机正好属于这类），配对成功时在应用外置目录里留一份
  信任库备份（`Compat.legacyTrustBackupDir`），重装后打开信任库时自动恢复。备份写失败不影响本次配对；
  用户确认「清除配对记录」时备份一并删掉，不会在下次恢复回来。
- **蓝牙地址来源变了导致 deviceId 变**（开/关蓝牙、系统属性一时读不到），手机就把车机当成另一台车。
  现在连接时如果信任库里有配对时用的本机身份，且用户没手填蓝牙地址，就**沿用那个 deviceId**
  （`ReceiverConfig.deviceIdOverride`），车机在手机眼里还是同一台车，免码回连照常工作；
  手填地址变了是用户有意换身份，仍按新地址算。

认证本身不能取消：HiCar 协议要求每次连接认证，手机上「蓝牙认证码 0000」是系统蓝牙的配对码，
和 HiCar 的 6 位连接码不是一回事（有线时车机会自动把连接码送给手机，不用手输）。

### 快速切换界面后音乐静音：回到投屏界面时自动重新申请音频焦点

车机别的应用在切换界面时拿走音频焦点，按协议要告诉手机「停下」（手机暂停播放），并放弃我们的申请。
之前回到 OpenHC 后没有任何地方重新申请，手机就一直停着，看起来就是「切换一次界面，音乐直接没了」。
现在应用界面回到前台时（`UiVisibility` → `AudioOutput` → `AudioFocusPolicy.uiVisible`），
手机还在要焦点的就按它上次要的类型重新申请，拿到后告诉手机接着放；
手机已经自己暂停（放弃焦点）的不替它抢。

### 4.x 有线音乐抗卡顿：垫底从 100ms 加到 250ms

2026-12-07 的实车日志（4.2.2 有线，v326）里音乐仍会卡：连上后头 15 秒放空 7 次；手机上切应用、
刚开音乐的那半分钟（22:18:58～22:19:28）放空 15 次，每次都是手机成段断供 300～400ms、再一口气补一波。
100ms 的垫底加上音轨 72ms 只够扛 250ms 左右的断供。现在安卓 5 以前的有线连接媒体/导航垫底改成
**250ms**（起播 330 / 削峰目标 350 / 上限 550，另有「声音延后」设置可再往上加）：

- 手机断供 300～400ms 时多数能被缓冲吸收，不再停一下、重新攒、再停；
- 纯听音乐延迟多 0.15 秒没有影响；看视频时音画差约 0.3 秒，属可接受范围（用户场景以音乐为主）。
- 同一份日志还看到手机在「补发积压」时一次性倒进约 8 秒音频（22:19:48～58 累计丢掉 7.9 秒），
  这是手机侧的问题，车机只能按上限截断，垫底大小不改变这段的听感。

同一份日志确认：v326 的防内存措施有效（Java 堆全程 6～8MB / 上限 384MB，native 约 7MB，播 3 分半
没有崩溃，最后是车主主动拔线）；视频链路 30 帧下丢帧 0、积压 0、解码 7～15ms，不需要再动。

### 4.2.2 车机性能优化：自动帧率封顶 30 帧、老系统声音多垫一点

比亚迪 4.2.2 车机（1024×600）上投屏滑动不跟手、音乐断断续续。车机的这些问题同源：帧率。

安卓 6.0 以前没有 `getAchievableFrameRatesFor`（API 23 才有），查不到解码器能力，自动帧率就按屏幕
刷新率声明了 60。4.x 车机是 2012～2014 年的硬件，解码器基本是 1080p30 档，手机按 60 帧送之后解码器
输入缓冲长期占满，解码线程和声音、界面抢 CPU：投屏滑动卡、音乐被拖断，严重时延迟越积越大还会把连接拖断。

- **自动帧率在安卓 5.0 以前的 4.x 车机上按 30 帧封顶**（设置里手动选了 30/60 的照旧按选的来；5.x 车机不动）。
  60Hz 屏默认就从 60 降到 30，解码负担减半，滑动明显跟手，声音也不再被挤。
- **安卓 5 以前的有线连接，媒体和导航音频多垫一点**（起播、削峰目标、硬上限都加，见 `AudioOutput`）：
  老车机 CPU 弱、Dalvik GC 停顿长，原来 80ms 起播扛不住几十毫秒的停顿，音乐就会断一下再接上。
  先垫 100ms；v327 起按实车日志加到 250ms（见上面「4.x 有线音乐抗卡顿」）。
- **安卓 5 以前的 AudioTrack 缓冲从 40ms 提到 60ms**（`AudioPreferences.playbackTuning`）：
  AudioTrack 太薄时，写入线程一被系统拖住就欠载，听起来是「咔」。

连接日志里会记「自动帧率封顶 30 帧」和声音的「起播/削峰目标/上限/音轨」参数，换参数前后可对比。

### 4.x 解码统计日志改成按时间记

诊断日志里统计行每 ~40ms 一行（86 秒写了 2000 多行），把解码线程拖慢了。原因：4.x 的解码靠 8ms 一次的
同步轮询驱动，「每 5 个 tick 记一行统计」在这个路径上实际是每 40ms 一行。现在改成按时间记（统计间隔 ×
记录间隔，默认 5 秒一行），高版本行为不变。同时 4.x 上统计快照从每 tick 一次（每秒 125 次对象分配）改成
每秒一次，解码线程提到显示优先级，减轻弱 CPU 上的 GC 和调度压力。

### 「播一会儿就没了」的防内存措施

4.2.2 车机上出现播放一段时间后进程直接消失。这种死法要么是闪退（CrashHandler 会留堆栈），要么是
被系统/别的应用杀（下次启动日志会写「上次没有正常退出」）。为了先排除内存：

- 应用开 `largeHeap`（Dalvik 堆上限从 48～64MB 提高）；
- 4.x 的视频帧缓存上限从 16MB 降到 8MB（1024×600 的帧很小，8MB 够攒十几秒，解码器卡住时也不会把堆顶满）；
- 统计日志每 5 秒带一行「Java 堆已用/上限，native 堆」——进程被 SIGKILL 时日志里没有堆栈，
  这行能看出死前内存有没有一路涨。

### 安卓 4.x 有线连接：数据口备用设置改走内核 ioctl，修「bulkTransfer 全部 0ms 返回 -1」

安卓 4.2.2 车机（比亚迪 MX9A0）上有线连不上：手机切到 USB 网卡、接口也抢到了，但第一次读就返回 -1，
耗时 0ms，重试 75 次后判链路断开；`reclaim`（重抢接口 + 清端点 HALT）也救不回来。

根因不在端点 HALT，而在备用设置的切法。安卓 4.x 没有 `UsbDeviceConnection.setInterface`（API 21 才有），
原来用标准请求 SET_INTERFACE 走 `controlTransfer` 代替。**手机收到请求会照做，但车机内核 usbfs 的端点表
（`dev->ep_in[]/dev->ep_out[]`）不会更新**——这张表只在 `usb_set_interface()` 里填。表里仍认为数据口
「没有端点」，之后每次 `bulkTransfer` 都在提交 URB 时以 -ENOENT 立刻失败（Java 层看到的就是 0ms 的 -1）。
用户态进入 `usb_set_interface()` 的唯一入口是 `USBDEVFS_SETINTERFACE` ioctl。

这一版加了一个约 2KB 的 JNI 垫片 `libopenhc_usbioctl.so`（`platform/native/usbioctl.c`，四种 ABI，
纯系统调用、不依赖 libc，安卓 4.1+ 可加载）：通过隐藏的 `UsbDeviceConnection.getFileDescriptor()` 拿到
usbfs 的 fd，发 `USBDEVFS_SETINTERFACE` 切数据口（等价于内核 `usb_set_interface`），
`USBDEVFS_CLEAR_HALT` 清端点，`USBDEVFS_GET_INTERFACE` 回读内核记录的备用设置写进连接日志。
垫片不可用（ABI 没打进包等）时仍退回原来的标准请求，行为与旧版一致；安卓 5.0+ 照旧用官方 `setInterface`。
`jniLibs` 改为解压安装（`useLegacyPackaging`），否则 API < 23 的系统加载不了包里的 .so。

### 车机蓝牙地址多两条自动读取的路，蓝牙关着时不再误导人去手填

安卓 4.x 的车机上，设置页常显示「车机蓝牙地址：未取到」，看着像必须手填。其实这一版只有在用无线（扫码）连接时才必须要有
真实地址，数据线连接没有地址照样能连。读不到的原因有下面几种，这次都补上了：

- **蓝牙关着。** 安卓 6.0 以前，蓝牙没开时系统接口不给地址，车机又没把地址写在常见属性里的，就什么都读不到。
  现在设置页会直接提示「车机蓝牙现在是关着的」，并说明打开蓝牙后重新进入这一页就能自动读到。无线连接开始前的检查也改成
  先看蓝牙开关：以前蓝牙关着、地址也没读到时，提示的是「没有读到蓝牙地址，请在设置里填写」，现在提示「请先打开车机蓝牙」
  （首页有打开蓝牙的按钮）。首页空闲时的那行说明同样按这个顺序。
- **车机的安卓系统里没有蓝牙。** 有的车机（手机照常连车机放歌）的蓝牙由另一个模块管，安卓系统里没有蓝牙适配器，本应用
  既读不到地址、也用不了无线连接。以前这种情况和「蓝牙关着」混在一起，提示「打开后会自动等手机回连」，车主点了「打开蓝牙」
  也没有用。现在单独说明「安卓系统里没有蓝牙，请用数据线连接」，不再给「打开蓝牙」按钮；开机静默连接遇到这种情况直接在后台
  等插线，不再为此打开界面。「蓝牙关着」的提示也写明只影响无线连接，数据线连接不受影响。
- **地址存在本应用不认识的属性名里。** 以前只查固定的一份属性名清单，现在前面那些来源都读不到时，会把 `getprop` 列出的
  全部属性翻一遍，找名字像蓝牙、值像地址的（名字像 WiFi、网卡属性的不要），不用再接 ADB 去找。另外多读了蓝牙芯片在
  系统里的节点（`/sys/class/bluetooth/hci0/address`）。设置页「自动读取本机蓝牙地址」列出的候选里也会出现这些新来源。

读不到地址时，连接日志里会多记一笔：蓝牙开关状态，以及每个来源读到的原始值（含占位值），对着日志就能看出车机把地址放在了
哪里。应用每次启动时也会把这一笔记在日志开头。

## 0.3.5-android4（2026-12-04）

### 修微信语音期间同一份声音被两个播放器各放一遍

手机在数据连接已经送声音的同时，控制连接上也在送同一份声音。两条路各自按自己的分路规则建播放器：
控制连接那一路不带包尾路号（按 SSRC 1000 当第 0 路，判成媒体，250ms 缓冲），数据连接那一路带包尾路号
（第 1 路、用途 2，判成通话，80ms 缓冲）。同一句话被两个播放器各放一遍，缓冲还差两三百毫秒，
听起来是糊、闷、像被压住。

新增 `ControlAudioSupersede`（纯逻辑 + 单元测试）：数据连接 1.5 秒内收到过声音时，控制连接那一路的包
全部丢弃，第一次命中时把它已经建出来的播放器一起关掉。老鸿蒙（3.0 / 4.x）的数据连接一直连不上、
只有控制连接在送声音，这时永远不会命中，行为不变。

### 修「播放器放空后接着放，声音抢拍 / 一句话重复」

`AudioPlayer.checkStarved()` 放空重新攒数据时没清音轨里残留的旧数据，恢复后先放的是上一次的尾巴，
听感是抢拍、重复一小段。补上 `t.flush()` 并把已写帧数清零。

## 0.3.4-android4（2026-12-03）

### 修「用户态协议栈」档下永远卡在「等待手机连接」（319）

日志里是一对自相矛盾的记录：

```
VPN 授权：有；有线方式：设置里指定走用户态协议栈（不碰 VPN）
用户态协议栈已启动，开始处理手机连接
[2] 用户态栈: 协议线程意外结束：IllegalStateException: start 只能调用一次
```

`beginAttempt()` 里判断走不走用户态用的是 `userStackMode = !vpnGranted`，而 `startWired()` 里用的是
`WiredRoutePolicy.decide(设置, 授权)`。设置选「总是用户态协议栈」、同时 VPN 授权还在时，两个判定分叉：
先启了内核版 `SocketRunner`（把 session 启动掉、在内核里开了控制端口监听），接着 `UsbSocketRunner`
又要 `session.start()`，撞 `check(!started)` 直接抛异常。用户态栈一启动就死，手机连控制端口的包既到不了
内核监听（没有 TUN，地址不在内核里），也没人从 USB 收，界面就一直停在「USB 网络已通，等待手机连接」。

现在路由只在 `beginAttempt()` 里算一次，结果存进 `Attempt.route`，`userStackMode` 由它派生，
`startWired()` 复用同一个结果，不再各算一遍。中途授权状态变化也不会再让两者分叉。

### 修「总是 TUN」点授权没反应、认证失败被拔线提示盖住（318）

**点「授权 VPN（必须）」不弹系统授权页。** android4 分支把「开始连接不问 VPN 授权」写进了
`MainActivity.continueStart()`——注释说没有授权会自动改走用户态协议栈，所以整段 VPN 检查被删掉了，
`VpnConsent.request()` 在全仓也就再没有调用点。结果「总是 TUN」档下那个按钮执行的是「重新开始连接」，
而没有授权时 TUN 必然建不起来、会话立刻结束，用户看到的就是「点了毫无反应」。
现在按档位区分：选了「总是 TUN」时先 `VpnConsent.request()` 拉起系统授权页，同意后接着开始这次连接；
其余档位照旧直接开始（自动降级到用户态协议栈）。

**「这次插入已经用过」把真正的原因盖住了。** 手机发来 `has_pin=false`（它认为配过这台车机、要免码回连），
车机上却没有它的信任记录 → `AuthFailed(NotTrusted)`。这个失败被当成普通的会话结束处理，
于是先进入「拔线重插」阶段，界面上只剩「这次插入已经用过，手机不会再响应车机」——
而拔插多少次都过不去，手机不会改发 `has_pin=true`。
现在 `NotTrusted` 不再进拔线重插阶段，界面直接显示「手机要求免码回连，但车机上没有它的配对记录。
请在手机上删除这台车机，再重新连接配对」，诊断日志也单独记一行。

### 设置里加「有线连接方式」三档（314）

以前有线连接的路子是写死的：有 VPN 授权走 TUN，没有就走用户态协议栈。这个规则对大多数车机合适，
但碰到车机上常开代理（Clash 之类）就不好办——系统同一时间只允许一个 VPN 生效，代理开着时本应用的
TUN 起不来，只能被迫走用户态协议栈，而用户并不知情。

设置 → 连接方式 → 「有线连接方式」，三张卡片：

- **自动**（默认）：有 VPN 授权走 TUN，没有就降级到用户态协议栈。**和以前的行为完全一样**，
  卡片上会直接写出当前会走哪条路。
- **总是 TUN**：一律走 TUN。没授权时明确提示「授权 VPN（必须）」，不再悄悄降级。
- **总是用户态协议栈**：完全不碰 VPN，和车机上的代理共存。

连带处理：开机静默连接在「总是 TUN」且无授权时会打开界面（否则后台等插线必然连不上，用户看不到授权按钮）；
「总是 TUN」档下首页提示和按钮文案从「可选」改成「必须」。

注意：两条路的 **USB 层完全一样**（都是 `NcmUsbLink`），所以这个设置**不能**解决「USB 读 0ms -1」那类
端点被抢的问题——那个故障在分流之前就发生了。

### 安卓 4.2.2 上退出线程闪退（313）

`HandlerThread.quitSafely()` 是 API 18（安卓 4.3）才有的方法，安卓 4.1～4.2 上直接调会 `NoSuchMethodError`。

全仓 5 处调用里有 2 处完全没有版本保护（`CarHotspot`、`WifiDirectGroup`），在 4.2 车机上必然闪退。
统一收进 `PlatformCompat.quitThread()`：18+ 走 `quitSafely()`，低版本退化成 `quit()`
（这些线程的收尾消息都是 `post` 立即投递的，没有延迟消息，两者行为一致）。

### 首页「快速回连」默认改成关闭（315）

不少车机（蓝牙广播被定制 ROM 拦掉、手机蓝牙连上的通知被系统拦掉）拨不通，按钮留在首页只会让人误点。
默认关掉，需要的人去设置里打开。已有用户的选择不受影响（存过值就按存的来）。

### 版本名对齐 0.3.4-android4（317）

这一版的内容就是 0.3.4 那一套（三档有线连接方式 + 快速回连默认关 + 文案改「快速回连」），
版本名跟着主线一起走到 `0.3.4-android4`，不再停在 0.3.3。

### 文案改成「快速回连」（316）

按钮和设置项的文案从「快速连接」改成「快速回连」——它做的事是拨**上次连成功过的那台手机**，
不是随便快速连一台，「回连」才说得准。设置项标题同步改成「首页显示『快速回连』」。

## 0.3.3-android4（2026-12-02）

### 端点 HALT：接管成功后数据面立刻死掉的根因

311 的接管逻辑实测**成功**了（23:09:02、23:10:14 两次都是「接管已切成 USB 网卡的手机」→ `Connected`），
但连上之后数据面立刻死掉，一直读到链路断开。日志特征：

```
23:09:04.103  USB 读返回 -1（第 1 次）  只用了 1ms
23:09:05.171  USB 读返回 -1（第 51 次） 只用了 0ms     ← 超时设的是 500ms
23:09:09.215  接口被别的进程抢走过，已重新抢回来        ← reclaim「成功」
23:09:09.344  第 251 次 … 0ms                        ← 抢回来还是 0ms -1
23:09:10.733  连续出错 75 次，判定链路断开
```

**`0ms` 是决定性线索**：`bulkTransfer` 超时 500ms，真超时会耗 500ms 才返回；0ms 立刻 -1 说明端点处于
**HALT（STALL）** 状态——端点一旦 HALT，之后每一次传输都立刻失败，怎么重试都没用。

谁把它弄 HALT 的：喵驾（`com.didi365.miudrive.server`）是系统级应用，不经 USB 授权直接操作 usbfs。
它抢走 NCM 数据口时如果传输正进行到一半，端点就被置成 HALT。我们把接口 claim 回来时接口归属恢复了，
**但端点状态还是 HALT**——所以光 `reclaim()` 不够，这也是为什么日志里 reclaim 报「成功」却毫无作用。

代码里原来**一处 `clearHalt` 都没有**（`UsbDeviceConnection` 没有公开 API，只能走标准请求）。

三处改动：

1. **`clearHaltCompat`**（`NcmUsbLink`）。用标准请求 `CLEAR_FEATURE(ENDPOINT_HALT)`
   （bmRequestType 0x02、bRequest 0x01、wValue 0）走 `controlTransfer`，清 IN / OUT 两个端点。
2. **`open()` 里也清一次**。日志显示第 1 次读就是 1ms -1，说明端点**进 open 时就已经是 HALT**
   （上一任持有者被踢开时留下的），所以不能只在 reclaim 时清。
3. **reclaim 允许重复**。原来 reclaim 一次失败就判断链；喵驾会反复抢，现在最多试 5 次
   （`MAX_RECLAIM_ATTEMPTS`），每次成功都重置计数。

### 进程被杀后能接管已经切成网卡的手机

诊断日志（22:42～22:45）暴露了真正的根因，和「授权等待不够」不是一回事：**OpenHC 的进程在连接过程中被杀了 5 次**。

证据是「第 N 次连接」的编号反复回到 1。`attemptCounter` 是进程内字段，只增不减，同一进程不可能出现两次「第 1 次连接」。
这些死亡全是硬死：没有闪退堆栈（CrashHandler 没捕获）、没有「会话结束」、没有「已收尾」，是 SIGKILL 的样子。
死亡时机全部卡在「请求 USB 授权（USB_NETWORK）」之后 4～5 秒——也就是**喵驾抢到前台、OpenHC 退到后台的那几秒**。

进程一死，会话没了；手机却已经切成 USB 网卡了。新进程起来后 `WAIT_PHONE` 只找**普通状态**的手机，
而手机现在是 NCM 状态，找不到 → 干等「等待插线」，直到用户手动点停止。

三处改动：

1. **启动标记**（`AppSettings.processRunning`）。每次启动记 pid 并判断「上次是否还活着」，
   日志里直接写「上次没有正常退出，是被系统或别的应用杀掉的」。以后不用再靠编号去猜死因。
2. **接管已切成网卡的手机**（`WiredSessionConfig.resumePort` + `WiredSession.resumeOnNcm`）。
   发 carInfo 前把控制端口存下来（`AppSettings.pendingControlPort`），连接彻底收尾时清零。
   重启后若还存着端口、且车机上真有一台 NCM 状态的手机，就跳过 carInfo 直接走 `openNetwork`。
   **端口必须复用**：手机是拿 carInfo 里那个端口来连车机的，新进程换端口它不会重连。
3. **授权框去重**。日志 22:43:29 出现两次相隔 150ms 的「请求 USB 授权」，是回到前台补授权和
   `awaitPermission` 自带的检查撞在一起了，会叠两个框。两次请求至少隔 1.5 秒。

### 插线被别的应用抢前台导致连接失败：四道补救

车机上插线时常被别的应用抢到前台（AutoKit、喵驾这类同样盯着 USB 网卡的应用）。用户去关掉它的工夫，
系统的 USB 授权框会被当成「取消」，或者干脆等到超时。原来的逻辑一失败就结束会话，而这时 carInfo 早发出去了，
`replugRequired` 是 true，用户被迫拔线等 5 秒重插——明明只是切走了一下。

四处改动：

1. **USB 网卡授权等待 30 秒 → 120 秒**（`WiredTimeouts.usbNetworkPermissionMs`）。原来 30 秒，
   用户找到并关掉抢占的应用再切回来，很容易不够。
2. **第二段授权失败可以原地重试**（`PermissionRetryPolicy`）。手机已切成 USB 网卡（carInfo 已发）时，
   授权被拒或超时先重新弹框，最多两次，不必拔线。第一段失败不重试：那时手机还在普通状态，
   结束会话不会要求拔线，反复弹框只会烦人。
3. **回到前台补一次授权**（`WiredSession.onUiForeground`，由 `MainActivity.onResume` 调）。
   正在等授权时被抢走前台，切回来立刻复查：授权其实给了就直接继续，没给就重新弹框。
   不用用户自己发现「卡住了」再去拔线。
4. **超时前复查授权**。有些车机会在后台悄悄把授权给了、广播却没送到，超时回调里先查一次
   `hasPermission` 再判失败，免得白等一轮。

注：第 3 条排在 `startIfPlugged` 之前——后者只在「没在连接」时才动手，而等授权时是有连接的。

### 日志带上版本号 + 闪退堆栈也进诊断日志

两个都是排查时卡过的坑：

1. **每行日志前面带上版本号**（`v0.3.3-android4(309) `）。以前日志里没有任何版本标识，手上一堆包
   （303～309）时根本分不清车上跑的是哪个；日志超过 512 KB 只留最后一段，开头那次启动的记录会被裁掉，
   连「启动时打的版本」都留不住。所以做成每行都带：截哪一段都看得出是哪个版本。
   平台层（`DiagLog`）和落盘层（`DiagnosticLog`）各加一次，落盘那一份由 `DiagnosticLog` 统一加，
   logcat 那一份由 `DiagLog` 加，不会重复。
2. **全局崩溃捕获**（`CrashHandler`）。以前没有 `UncaughtExceptionHandler`，闪退堆栈只打到系统 logcat；
   而车机上普通应用读不到 logcat（安卓 4.1 起 `READ_LOGS` 是系统签名权限），用户能导出的只有应用自己
   写的诊断日志——最该看的崩溃现场反而拿不到。现在闪退时把完整堆栈（含 `Caused by`）写进诊断日志，
   并带上版本号、机型、系统版本、线程名。
   - **不受「记录连接日志」开关影响**：开关是给逐帧日志省开销的，崩溃一辈子只有一次，关着也得留下。
   - 记完把异常交回系统默认处理器，该弹的「应用已停止」照弹，不改变系统行为。
   - 记日志本身出错时吞掉，绝不盖掉原始崩溃。

### 视频延迟和断连的真凶：解码器阻塞了协议线程

上一轮以为断连是 USB 写阻塞，实测（307 之前）发现还有一条更硬的路径：**解码器的输入缓冲满了**。

车机 rk3399 的硬件解码器 `OMX.rk.video_decoder.avc` 解 1920×1080 只能出约 32 帧/秒，
而手机按声明的 60 帧送（实测输入 55～60 帧/秒）。输入一直多于输出，解码器输入缓冲长期占满，
内核日志连刷 `Rkvpu_SendInputData(495): stream list full wait`，`queueInputBuffer` 一次能卡几秒。
送帧原来就在协议线程上做，于是协议线程跟着停，最后手机主动 TEARDOWN（日志：`Ended(投屏结束（PEER_TEARDOWN）)`）。
同一原因还造成解码延迟从 13 ms 一路爬到 500～600 ms——这就是「不跟手」。

三处改动：

1. **送帧挪出协议线程**（`VideoDecoder.queueAccessUnit`）：不在解码线程上调用时，帧先复制进有界队列
   （`Options.maxQueuedFrames`，默认 8 帧，带缓冲复用），由解码线程取出再送进解码器。协议线程只做复制和入队，
   永远不会被 `queueInputBuffer` 阻塞。队列满了说明解码器长期跟不上：整队作废、等下一个关键帧接上
   （继续排队只会让延迟越积越大）。
2. **软件解码选项**（设置 → 画面 → 解码方式）：硬件优先（默认）/ 软件解码。选软件时只用系统自带的
   `OMX.google.h264.decoder`，不用厂商硬件解码器；万一软件解码器也配不起来，自动退回硬件优先，保证出画面。
3. **软解时声明帧率封顶 30 帧**（`DisplayPlan.SOFTWARE_DECODE_MAX_FPS`）：软件解码解 1080p 大约只到 30 帧，
   声明 60 只会让输入缓冲一直占满。选软件解码后设置页帧率项会提示这一点。

4. **软解时把画布缩到 720p 以内**（`DisplayPlan.SOFTWARE_DECODE_MAX_SIDE = 1280`，DPI 同比例缩）：
   这台车机的 `OMX.google.h264.decoder` 只在 `/etc/media_codecs_google_video.xml` 里声明到 1280×720，
   1080p 直接配置失败。缩到限制内才真能软解，配置失败也会自动退回硬件优先。

无线投屏也改用同一份解码器设置（以前无线路径没读「上屏节拍」等选项，有线无线表现不一致）。

### 实测（rk3399 + 手机有线）

| 场景 | 延迟 | 积压 | 丢帧 |
| --- | --- | --- | --- |
| 硬件优先 @ 声明 60 帧 | 爬到 500～600 ms | 涨到 18 | 持续累积，最终 PEER_TEARDOWN |
| 硬件优先 @ 声明 30 帧 | 均 10～14 ms | 0～1 | 0（连跑 3 分钟不劣化） |
| 软件解码 @ 声明 30 帧（1280×720） | 均 84 ms 首屏、随后 15～30 ms | 0～3 | 0 |

结论：**这台车机真正的瓶颈是「声明 60 帧 > 解码器 32 帧能力」**，不是解码方式本身。
所以设置页的「画面流畅度」默认值就应该是 30 帧；软解是可选的兜底，代价是画布降到 720p。

### 按解码器能力自动给声明帧率设上限（能查到时）

系统给了 `MediaCodecInfo.VideoCapabilities.getAchievableFrameRatesFor(w, h)`，本来想用它自动限帧，
免得用户自己去试。**实测这台车机报 90 帧，实际只跑得出 32 帧——驱动报的能力不可信**，
所以这条路在这台车上不生效（日志里会打出「解码器上限 90 帧」）。代码保留：报了真实值的车机会受益，
查不到（安卓 4.1 没这个接口）或报得不实时，就退回用户设置，靠下面的队列兜底。

真正兜底的是送帧队列：解码器跟不上时队列会满、整队作废等关键帧，
所以即使声明 60 帧，延迟也不会像以前那样一路爬到半秒、把协议线程堵死。代价是丢帧。
想把帧率跑满又不丢帧，还是把「画面流畅度」设成 30 帧。

### 卡顿和「连一会儿自己断」：USB 写不再占着协议线程

有线连上之后画面卡、不跟手，一段时间后手机自己断开。查下来根因不在日志（日志是另一个问题，见下一节），
而在**发送路径**：`bulkTransfer` 是同步的，OUT 端点一忙（手机收得慢、端点 NAK）就要等到超时才返回，
而它原来直接跑在协议线程上。协议线程一停，读帧、推进协议栈、跑保活全停：

- 画面停在最后一帧，鼠标/触控不跟手；
- 保活每秒一轮、连续 10 轮收不到手机的 `GET_PARAMETER` 就判失活（`TcpKeepAlive.MAX_MISSES`），
  协议线程停够 10 秒，连接就自己结束了——这就是「一段时间后自动断开」。

现在发送挪到独立线程：协议线程只组帧入队（`UsbSocketRunner.sendLoop`），队列有上限（128 块），
积压到上限丢最老的帧。投屏丢几帧比把协议线程堵死好得多。

顺带去掉两处每帧都发生的分配：

- `deliverReceivedData` 以前**每收一帧都新建 64 KB 读缓冲**，投屏 30+ 帧/秒 ≈ 每秒 2 MB，GC 一忙画面就卡。
  现在复用同一块缓冲；TCP 资源列表也复用同一个 ArrayList。
- `sendEthernetFrame` 的组帧缓冲还在每帧分配（NTB 大小随帧变化，无法复用），但已不阻塞协议线程。

### 断开时能看出原因了

以前连接关掉只通知会话「关了一条」，日志里什么都没有。「连上一会儿自己断」时分不清是手机主动断、
还是我们的包没发出去、还是保活判死。现在 `UserSpaceStack.takeClosedConnections()` 带上
`TcpConnection.endReason`（`收到 RST` / `重传超过 8 次` / `挥手完成` / `TIME_WAIT 到期`），
日志里是一行 `连接已关闭 —— 192.168.66.150:xxxx→192.168.66.2:xxxx：收到 RST`。

### 设置里加了「记录连接日志」开关（默认开）

有线连上之后画面卡、声音会断，查日志发现问题出在日志本身：用户态协议栈每收一个以太网帧就打一条
「收到帧：… → DELIVERED」，投屏时每秒几十上百条，logcat 缓冲区被刷爆（`chatty` 开始丢日志），
诊断文件那边更糟——每写一行都 `appendText`，也就是开文件 → 写 → 关，全在协议线程上同步做，
光是开关文件就把协议线程拖慢，画面跟着卡、声音也跟着断。

现在设置 → 诊断里第一行是「记录连接日志」，默认开着：

- 开着：和以前一样，落盘 + logcat。
- 关掉：一行都不记——文件不写、logcat 也不打。应用层日志统一走新的 `AppLog`（`Log.i` 的替身，
  先看开关再决定要不要拼字符串、要不要写），平台层 `DiagLog` 也加了同一个开关，
  投屏时协议线程上不再有任何日志开销。改动立即生效，不用重启。
- 设置存在 `AppSettings.diagnosticLogEnabled`，应用启动时读出来，进程重启后保持。

顺带修掉两处日志本身的开销：

- `UsbSocketRunner.handleFrame` 只在前 20 帧打明细（握手那几帧排查最有用），后面的帧只走计数器；
  以前的条件是「不是 ARP 忽略就打」，等于每个 TCP 数据帧都打一条。
- `DiagnosticLog.append` 复用同一个 `BufferedWriter`，不再每行开一次文件；每行仍然 flush，
  拔线或被杀时不会丢最后几行，但代价从一次 open/close 降到一次 write 到页缓存。

### 有线连接不再依赖 VPN 授权

安卓 4 车机上这条一直卡着：有线连接要建一块 TUN 网卡让内核转发手机的流量，而建 TUN 要先拿到 VPN 授权。
不少老车机（定制 ROM）要么没有 `VpnService` 可用、要么授权框弹不出来，连接就停在这一步。
「用 adb 给网卡配地址」那条路也试过，实测不行：普通应用拿不到 `CAP_NET_ADMIN`，`ip addr add`、
`ifconfig`、`ndc` 全部 `Operation not permitted`，`adb root` 在正式版系统上也被拒。

现在换掉前提：**不碰内核网络栈**。自己实现 TCP，直接从 USB 网卡的数据口收发以太网帧，ARP、IPv4、TCP
全在应用进程里跑完。手机的流量进不到内核，也就不需要 TUN，不需要 VPN 授权，不需要任何特权——
和装个普通应用一样。检测到没有 VPN 授权时自动走这条路，有授权时照旧走 TUN（内核转发更快）。

VPN 授权因此从「必须先过的关卡」降级成「有更好」：之前点「连接插着的手机」会先查授权、没授权就弹框
并把连接挂在那里等结果，根本走不到「有线还是无线」的分派；现在两处前置检查都去掉，只在
`startWired` 里按 `VpnConsent.isGranted` 选实现。两种都能连，没有理由为这件事打断用户。

- `MainActivity.continueStart()`：不再查授权，直接分派。
- `MainActivity.onActivityResult(REQ_VPN)`：不再决定「开不开始」，只记一笔；`pendingStart` 不再被 VPN 挂住。
- `MainActivity.onResume()` 的自动插线：之前「没授权就不自动开始」，现在插着就开始。
- `ConnectionController.beginAttempt()`：去掉第二道检查，只记一笔这次走哪条路。
- `SilentConnectPolicy.wiredRoute()`：没有授权时不再打开界面等授权，一律在后台等插线。
- 首页那个「去授权」按钮只在 `Notice.VpnConsentRequired` 出现时显示（TUN 建不起来的兜底），
  文案改成「授权 VPN（可选）」，说明也改成「这次没能建起虚拟网卡，改用自带协议栈也行；想走更快的系统转发可以授权」。

新写的部分都在 `platform` 层：

- `net/tcp/`：TCP 实现。`Seq` 是 RFC 1982 的回绕安全序号运算（所有比较转成环上距离）；
  `TcpHeader` 大端编解码（含 MSS、窗口缩放选项）；`SendBuffer` 是待确认队列（SYN、FIN 各占一个序号）；
  `ReceiveBuffer` 做乱序重组——表里只存「已收到未取走」的数据，`rcvNxt` 从表派生，避免两个指针各走各的；
  `TcpConnection` 是状态机（握手、收发、重传、挥手、TIME_WAIT）。
- `net/stack/UserSpaceStack`：协议栈总控。ARP 复用原来的 `EthernetEndpoint`，IPv4 分派 TCP/UDP，
  连接表按四元组维护。两处容易错的地方踩过了：IPv4 的「总长」字段是头+载荷，不是只有载荷；
  TCP/UDP 的校验和必须带伪首部（拿普通校验和去验恒为假，会把所有包都丢掉）。
- `app/.../connection/stack/UsbSocketRunner`：替代原来的 `SocketRunner`，协议层一行没改。
  一条线程读 USB 拆 NTB 帧，一条线程跑会话 + 协议栈 + 组帧写回。
- `WiredSessionConfig.NetworkMode`：`VPN_TUN` / `USER_STACK` 两种模式；`WiredSession` 在用户态模式下
  跳过 VPN 检查、不建 TUN，直接把链路交给上层。

### 有线连接的诊断日志现在落盘了

车机上的普通应用读不到 logcat（`READ_LOGS` 是系统签名权限），有些车机的 adb shell 也被限制，
有线连接出问题在车机上完全看不到现场。现在平台层（USB 授权、carInfo、等手机切成 USB 网卡、TUN、
解码器、声音）的日志统一走 `DiagLog`，接到应用层已有的诊断日志文件上，和无线那条线写在同一份里。
调试细节（量大）只留在 logcat，不挤掉真正要看的现场。

### 修：安卓 4.x 车机上数据口备用设置取错，一帧数据都收不到

手机切成 USB 网卡后，NCM 数据口有好几个「备用设置」（alternate setting），只有一个带批量端点：
```
接口 0 备用 0   CDC NCM 控制口（类 2 / 子类 13），带中断通知端点
接口 1 备用 0   CDC 数据口（类 10），没有端点      ← 没有端点
接口 1 备用 1   CDC 数据口（类 10），批量 IN + OUT ← 真正收发用这个
```
切换备用设置要拿备用设置号，而 `UsbInterface.getAlternateSetting()` 是安卓 5.0（API 21）才有的方法。
之前的代码在低版本上写死返回 `0`，于是把数据口切到了**那个没有端点的备用 0**——之后 `bulkTransfer`
每次都在 3ms 内立刻返回 -1，数据面一帧也收不到，连接在 0.58 秒后就被判成断开。

这是从一台安卓 4.2（API 17）车机的诊断日志里定位的：29 次连接全部失败，每次都停在
`ControlListening` 之后 0.58 秒。安卓 7.1 的车机（有 `getAlternateSetting`）一直正常，所以这个 bug
只在 API 21 以下的车机上出现。

现在改成按描述符顺序数出备用设置号：安卓会把同一个接口的每个备用设置各展开成一项，所以
「这个接口号在 `getInterface(i)` 里第几次出现（从 0 起）」就是它的备用设置号。同时把
`NcmUsbLink` 里那个写死 0 的辅助函数删掉，`setInterfaceCompat` 改成必须传备用设置号，
从根上断掉再写错的可能；`reclaim()` 重新抢占接口之后也会把数据口切回去（重新 claim 会把备用设置复位成 0）。

### 修：断链判定太急，链路刚开就被判死

原来连续 25 次 USB 读失败就判链路断开。按每次 20ms 的间隔算只有 0.5 秒——手机刚切进 NCM、端点
还没就绪时读会一直立刻失败，链路刚开就被误判成断了。现在要三个条件同时满足才判死：不在启动
宽限期（5 秒）内、连续出错已持续至少 1.5 秒、次数达到上限。

另外判死之前会先试一次把 USB 接口抢回来：车机上如果装了系统级投屏应用
（`sharedUserId="android.uid.system"` 那种），它不需要 USB 授权就能直接操作 usbfs，会在我们收发期间
把 NCM 数据口抢走，表现就是 `bulkTransfer` 一直失败但设备和权限都还在。抢得回来就接着收发，
抢不回来才当链路真断了。这两条在 TUN 和用户态协议栈两条路上都生效。

### 修：端口 0 让协议线程直接崩溃

会话里的认证、DMSDP 控制、麦克风监听都是传端口 0 让系统分配，内核 socket 版执行器用
`ServerSocket.localPort` 回报实际端口。用户态协议栈一开始不支持端口 0，直接抛「端口非法: 0」
把协议线程打死。现在 `listenTcp` / `bindUdp` 都支持端口 0 自动分配并返回实际端口，
`UsbSocketRunner` 用它回报 `onListening`；分配临时端口时也会避开已被监听和 UDP 绑定占用的端口。

### 修：连上了但是没有声音

声音走 UDP（老鸿蒙和 HiCar 版本低于 15 时一律 UDP），保活也走 UDP。`UsbSocketRunner` 只做了 TCP：
UDP 数据报收进队列之后从来没有取出来交给会话，导致会话侧的音频端点 `onConnected` 永远不触发，
声音端点的连接事件等不到。现在每次推进协议栈都会把收到的数据报按本地端口找回对应的 UDP 资源，
交给 `session.onDatagram`。

## 0.3.2-android4（2026-12-01）

和主线 0.3.3 对齐「快速回连」这一项：

- 「首页显示『快速回连』」做成设置项（设置 → 连接方式），**默认开着**。之前这个按钮一直摆着、没有开关；
  车机拨不通（手机蓝牙连上的通知被定制 ROM 拦掉）时，把它关掉，首页就只剩「开始连接」，相关说明也一起消失。
- 首页那排按钮跟上面两张连法卡片对齐：宽屏（两张卡片并排）时「快速回连」「开始连接」按同样的总宽、同样的间距
  各占一半，左右边线和中间缝隙都压在卡片上；窄屏（卡片上下排）时按钮也上下排、各自满宽。
- 修好安卓 4.2（API 17）车机点「开始连接」直接闪退：两处都是用了 4.4（API 19）才有的 JDK 类/方法，一走到就
  `NoClassDefFoundError`。一是二维码：zxing 3.5.x 的编码器在类初始化时用 `java.nio.charset.StandardCharsets`
  （API 19 才有），二维码只在「等扫码」时才生成，所以平时不崩、一点连接就崩——降到 3.4.1，编码路径不碰这个类，
  `QRCodeWriter.encode` 签名不变。二是过了二维码之后的认证：AES-GCM 走 JCA 要 `GCMParameterSpec` 和
  `Cipher.updateAAD`（也是 API 19 起），改用 BouncyCastle 的 `GCMBlockCipher`（纯 Java，只用 API 1 的接口），
  输出格式不变（密文 ‖ 16 字节标签），GCM 标准向量测试照过。顺手把 animalsniffer 的签名档从 API 23 降到 API 16
  跟 `minSdk` 对齐——之前挂 23 的档等于没检查 4.1～4.3 缺什么，上面第二条就是这么漏过去的，现在构建期就会报
  `Undefined reference`。

## 0.3.1-android4（2026-11-30，续四）设置项改名「车机主动连接」，说明和提示重写

「让车机连这台手机」这个名字只说得清动作、说不清是什么场景，改成「车机主动连接」——直接说这件事本身：
车机主动去连手机（RFCOMM 客户端方向）。

说明里的括号原来写「（扫码连不上、日志里是 Error: -1 之类）」，两处都含糊：没说清什么时候才该用它，
「之类」也没说还有什么。现在写成「平时不用管：扫码那条路走不通时（车机不给本应用开蓝牙监听，日志里是
Error: -1、-2 这类）才用这里——改由车机去连手机」，先说「平时不用管」，再说清触发条件。

其余几处一起改：

- 对话框说明：写明第一次连要在手机上输入车机屏幕显示的 **6 位** 连接码。
- 没配对时的提示：补上「有些车机叫『蓝牙音乐』」——老车机的蓝牙入口不在「设置 → 蓝牙」里，车主找不到。
- 手填地址：括号从「格式 AA:BB:CC:DD:EE:FF」改成「12 位十六进制，如 AA:BB:CC:DD:EE:FF」，说清是什么格式。
- 连接提示也改用手机名，不再摆蓝牙地址。

同一套改动同步到 main 分支（`strings_diagnostics.xml`），main 上这项的按钮文案是「选手机」。

## 0.3.1-android4（2026-11-30，续三）「快速回连」的说明和提示改成手机名，不再摆蓝牙地址

「快速回连」下面那行说明和点下去之后的提示原来直接把记录里的蓝牙地址印出来
（`快速回连：直接连上次那台手机（AA:BB:CC:DD:EE:FF）`），车主看不出是哪台手机。现在按地址去车机蓝牙的
已配对设备里查名字，显示成「（HUAWEI Mate 40）」；读不到名字（没配对过、没有「附近的设备」权限）时退成
打码的地址「蓝牙地址 AA:**:**:**:EE:FF」，既能对上是哪台，也不把完整地址摆在屏幕上。

- `wireless/PhoneLabel.kt`（新）：`of(context, address)` 优先蓝牙名、读不到退打码地址；`maskedAddress(...)`。
- `wireless/PairedPhones.kt`：新增 `nameOf(context, address)`，按地址在已配对设备里查名字。
- `ui/HomeView.kt`：`home_quick_connect_note` 的占位符换成 `PhoneLabel.of(...)`。
- `MainActivity.kt`：`home_quick_connect_toast` 同样换成手机名。
- `strings_ui.xml`：新增 `phone_label_unknown`（「蓝牙地址 %1$s」）。

## 0.3.1-android4（2026-11-30，再续）车机 WiFi 开着时先关掉再开热点，无线连接不再卡在「热点没起来」

安卓 8.0 以下的系统走旧的 `setWifiApEnabled` 开热点。有些车机（实测 GM-W，安卓 5.1）在**自己 WiFi 开着**的时候
调这个接口是静默失败的：系统收下了调用、状态机也进了 `SoftApStartedState`，但 `ap0` 一直起不来，
`getWifiApState()` 始终不是 ENABLED，应用只能轮询到 10 秒超时报「申请开热点后 10 秒热点还没起来」。
手动把 WiFi 关掉再开热点就正常——所以这不是哪次改动引入的，是这块一直缺的兜底。

现在申请热点前先看车机 WiFi：开着就先关掉，等它真的关下去（实测 GM-W 约 300 毫秒）再申请；关掉的 WiFi 由
`WifiRestore` 在连接结束后打开，和原来「单射频车机开热点会顶掉 WiFi」那条路是同一套恢复逻辑。

- 安卓 8.0 起走 `startLocalOnlyHotspot`，系统自己处理终端 WiFi，不动它（实测安卓 9 车机开着 WiFi 也能开热点）。
- 关 WiFi 等 6 秒还没关下去（有些 ROM 关得很慢或关不掉）就不再等，直接申请热点——继续等只会把整次连接拖到超时。
- `platform/.../wifi/HotspotStationRules.kt`（新）：`needsStationOff(sdkInt)`、`decide(...)`，纯逻辑、JVM 单测覆盖。
- `platform/.../wifi/LocalHotspot.kt`：`requestNow()` 前先过 `requestAfterStationOff()`；`disableStation()` 关 WiFi；
  `releaseNow()` 清掉还在排的关 WiFi 轮询。
- `platform/src/test/.../HotspotStationRulesTest.kt`（新）：安卓 8.0 起不插手、WiFi 本来关着直接申请、
  开着先关再等、等满 6 秒放弃等待、安卓 4.1～7.1 都要管。

## 0.3.1-android4（2026-11-30，续）首页加「快速回连」：一键拨上次那台手机

首页「开始连接」左边多了一个「快速回连」。它做的事和设置页「让车机连这台手机」完全一样——车机主动去连手机的
蓝牙控制服务——区别只是不用手选：直接拨上次连成功的那台手机（`WirelessPreferences.lastPhone`）。开着「只用数据线
连接」时不显示，和「开始连接」一样只在无线这条路出现。

还没有用无线连成功过任何手机时，按钮照样在，点了只弹一句「先用『开始连接』扫码连一次，之后就能一键回连」，
不会去拨一个不知道是谁的地址。按钮下面那行说明也会写出当前会拨哪台（蓝牙地址），连成功过一次以后才有。

- 两个按钮并排各占一半宽：`pillButton` 自带 180/320dp 的 `minWidth`，直接排会叠起来超过卡片宽，窄屏上文字被挤成
  竖排（第一次改完在 GM-W 上就是这样），所以这排单独按卡片可用宽算好宽度、把 `minWidth` 清掉。
- 日志里区分来源：`WirelessStartFlow.reconnect(address, why)` 多一个 `why`，设置页触发写「设置页指定」，首页触发
  写「首页快速回连」，排查时能看出这次是谁发起的。
- `ui/HomeView.kt`：`WirelessActions.onQuickConnect`、`quickStartRow`、`idleButtons`/`idleLines` 多收一个 `lastPhone`。
- `MainActivity.kt`：`quickConnect()` 取 `lastPhone`，没有就提示，有就走 `wirelessStart.reconnect(last, "首页快速回连")`。
- `wireless/WirelessStartFlow.kt`：`reconnect` 增加 `why` 参数，`pendingReconnect` 改成带着它一起记。

## 0.3.1-android4（2026-11-30）修好安卓 4.2 车机点无线连接就闪退

安卓 4.2（API 17）车机上点「开始连接」直接闪退，一个提示都没有。查到两个都是「用了 4.4 才有的接口」的问题，
两个都得修，只修一个的话过了二维码还会在认证阶段再崩一次。

**一、二维码库用了 4.4 才有的 `StandardCharsets`。** zxing 3.5.3 的 QR 编码器在类静态初始化块里就取
`java.nio.charset.StandardCharsets`，这个类安卓 4.4（API 19）才加。平时不生成二维码所以没事，一点连接要出二维码、
类一加载就 `NoClassDefFoundError`。降到 zxing 3.4.1——QR 编码那一路 13 个类完全不碰 `StandardCharsets`（静态块改用
`Charset.forName`），对外接口和输出都没变。

**二、认证用的 AES-GCM 依赖 `GCMParameterSpec` 和 `updateAAD`，也是 4.4 才有的。** `core:auth` 的 `AuthCrypto.AesGcm`
原来直接走 JCA 的 `AES/GCM/NoPadding`，在 4.1～4.3 上同样一进认证就 `NoClassDefFoundError`。改成走 BouncyCastle 的
轻量级 `GCMBlockCipher`（纯 Java，只依赖 API 1），密文格式不变（密文 || 16 字节标签），用标准测试向量验证过和原来
JCA 的输出逐字节一致。这里没有按「给 GCM 套个 `IvParameterSpec`」那样改——GCM 的 nonce 和 CFB 的 IV 不是一回事，
混着用会让手机那边解不开。

**三、把 API 检查档从 23 拉到 16，以后不再漏。** 原来 animalsniffer 用的是 API 23 签名档，而本分支 minSdk 是 16，
等于「4.2 上没有的接口」检查不到，上面两条都是这么漏过去的。现在签名档换成 API 16（`android-api-level-16` 4.1.2_r5），
和 minSdk 对齐。

- 版本号 403 / 0.3.1-android4。号段是三位数：首位 4 = 安卓 4 分支，后两位跟主次版本号（0.3 → 403），
  能和主线（3xx/4xx）互相覆盖安装。
- `gradle/libs.versions.toml`：zxing 3.5.3 → 3.4.1；新增 `android-api16-signature`。
- `build.gradle.kts`：animalsniffer 签名档 API 23 → API 16。
- `core/auth/.../AuthCrypto.kt`：`AesGcm` 改用 BC `GCMBlockCipher`。
- `app/.../settings/LogExport.kt`、`LogExportTest.kt`：拆出纯函数 `systemHasDocumentPicker(sdkInt)`，顺手修好一处
  编译不过的旧测试。

## 0.3.0-android4（2026-11-27）把主线 0.3.0 能用的更新搬过来，版本号跟到上游

主线合并上游 0.3.0 之后多了不少改动。这一版把其中**跟车机系统版本无关、安卓 4.1～7.x 上照样有用**的部分搬到本分支。
界面重做（主线用 Compose，本分支是原生 View）和「经车机网络 ADB 开热点 / 暂停搜 WiFi」这类新功能没有搬，
本分支的安卓 4 适配、蓝牙地址多路探测、车机主动回连、诊断日志导出都原样保留。

**一、车机蓝牙地址多认一个系统属性。** 上游 0.3.0 发现德赛西威一类车机把本机蓝牙地址写在
`persist.vehicle.bt.mac_addr`（普通应用可读），本分支原来只试自己那份 18 个属性的清单。现在这个属性也加进去了，
放在第二位（仅次于 `persist.sys.bt_addr`），老车机上读不到地址的情况会少一些。

**二、手机当场拒绝回连时不再干等两分钟。** 车机拨通手机后，如果手机上已经删了这辆车，手机收到「开认证子通道」
的请求不到 1 秒就回拒绝、什么都不弹。原来车机会把它当成「手机在弹框问用户要不要关热点」，留着控制通道等确认最多
2 分钟，期间一直重问。现在 3 秒内被拒算「当场拒绝」，立刻结束并提示「这台手机不认这台车机了，请重新扫码配对」；
手机真的在弹框问用户时约 10 秒后才回拒绝，照旧等确认、照旧重问。

**三、插线优先：真插上了手机就先用有线。** 界面开着时插上华为 / 荣耀手机、或者回到界面时手机正插着，只要
「拔线重插」的闸门开着（不是手机切换模式时的重新枚举），就开始有线。无线还在等手机（扫码等待、等回连、车机在拨）
时让给有线；手机已经连上无线时不管插线（多半是在充电），不会把无线断掉。手机插着却没在连时（点过停止、
还没同意 VPN 授权），首页多一个「连接插着的手机」按钮。用户在手机插着时点了「停止」，这次插入不再自动开始。

**四、改了要重新连接才生效的设置，回首页时提醒。** 进设置页时记下画面、方向盘按键、车机蓝牙地址、声音、
无线方式和车机热点这些「下次连接才生效」的项，回首页时对比。有连接正用着旧设置（已经连上，或者已经开始、
还在等手机）时弹框列出改了哪几项，说明要停止后重新连接才生效；没在连接时不提醒；只影响无线的项在只有有线连接时
不提醒。

- app：`BluetoothAddressPolicy.PROPERTY_KEYS` 加 `persist.vehicle.bt.mac_addr`。
- core:session：`WirelessReceiverSession` 记下请求认证子通道的时间，`QUICK_DECLINE_MILLIS`（3 秒）内被拒直接以
  `ReconnectFailed(needsPairing = true)` 结束，不再排重问。
- app：`ConnectionController` 加 `stoppedWhilePlugged`、`checkPlug`、`startIfPlugged`、`phonePlugged`；
  `ReconnectPolicy.phoneOnWireless`；`WirelessController.yieldToWired(plugged)`、`yieldWaiting(anyKind)`；
  `MainActivity` 新增 `StartKind.PLUGGED`；首页 `HomeActions.phonePlugged` 与「连接插着的手机」按钮。
- app：新增 `settings/ReconnectReminder.kt`（`PendingSetting`、`ReconnectReminder.changed`），`MainActivity`
  进出设置页时取快照、对比、弹框。
- 版本号 40300 / 0.3.0-android4（跟上游 0.3.0；号段仍在 4xxxx，能和主线 400 互相覆盖安装）。

## 0.2.11-android4（2026-11-26）握手超时不再猜：带上收发统计，并自动换加密链路再试一次

安卓 4.4 车机（系统 19）上的诊断日志显示，车机主动连手机这条路**链路是通的**（连上之后 `PhoneBluetoothConnected`
都出来了），但连上后 5 秒内手机一个字节都没回，只能报「握手没完成」。这一版针对这个现场做两件事。

**一、握手超时的时候把收发统计写进诊断文件。** 原来只报一句「握手没完成」，看不出是手机没发数据、发了但拼不出帧、
还是只缺某一项。现在 `NearbySession` 记着收到的字节数和帧数、发出的帧数、握手三要素（版本、摘要、加密）见到了哪些、
还有多少字节没拼成帧，超时时一起写进结束原因和诊断文件。同时把蓝牙控制通道这一层（`SessionLayer.NEARBY`）的诊断
也改成落盘——以前只有 DMSDP 层落盘，而这台车机读不到 logcat，这一层的现场以前根本拿不到。

**二、握手超时后自动换加密链路再连一次。** 车机主动回连原来一律用不加密的 RFCOMM 链路
（`createInsecureRfcommSocketToServiceRecord`）。安卓 5.1 车机上手机接受的就是它，但安卓 4.4 车机上
「连得上、一个字节不回」很像手机那边只认加密链路：不加密的链路上它不会回任何东西，而链路本身是通的，
所以只会表现成握手超时。现在握手超时后先关掉这条，改用加密链路（`createRfcommSocketToServiceRecord`）重连一次，
仍然不成才结束，结束原因里会写清是哪一种链路、收发统计是什么。手机连上来的方向不重试（那条本来就是手机的加密链路）。

- core:nearby：`NearbySession.handshakeProgress`（收发字节/帧数 + 握手三要素进度），`HandshakeTimedOut` 带上它。
- core:session：`WirelessAction.ConnectRfcomm.secure`；车机主动回连握手超时后改走加密链路重试一次（只试一次）；
  `WirelessReceiverSession` 在连上控制通道、握手超时时各记一条 NEARBY 层诊断。
- platform：`RfcommClient` 新增 `secure` 参数，按 SDP 连时选加密或不加密的 socket。
- app：`WirelessController` 把 NEARBY 层的诊断也写进诊断文件。
- 版本号 40211 / 0.2.11-android4。

## 0.2.10-android4（2026-11-25）回连被拒后车机主动重问，界面不再谎称「手机弹了确认框」

安卓 5.1 车机上实测发现两件事，这一版都修掉。

**一、车机被拒之后只会干等。** 手机拒绝开认证子通道（命令 4 回状态 1）之后，车机原来什么都不做，只是把控制通道留着等
120 秒，到点报「手机上一直没确认」。实车日志里手机拒完之后一直在等车机再问——双方互相等，白等两分钟。
现在被拒之后每 8 秒重发一次命令 3（业务标签不变，最多 5 次），手机随时同意都能接上；手机自己来请求开子通道也照旧接受。
总时限仍然从**第一次**被拒算起，重问不会把它往后推，所以手机一直不同意时该结束还是结束。

**二、界面在说谎。** 那句话原来写的是「手机上弹出了确认框，请在手机上点连接」，是从一次实车现象推出来的
（手机开着热点时会问要不要关），并不普遍成立。实车这次手机上根本没弹任何框，车主照提示去点手机自然找不到东西。
现在改成如实描述：手机没同意、车机正在重问，并给出真正有用的动作（点亮屏幕、别把 HiCar 切到后台）。

另外把 `NotTrusted` 的处置建议改对了：原来让用户「重新扫码配对」，可这台车机的蓝牙不让开 RFCOMM 服务端，
扫码本来就是走不通的那条路。现在说清楚是两边对「配没配对」的记忆不一致，并指向真正可行的做法
（手机蓝牙设置里忽略这台车机后重连）。

- core:nearby：新增 `repeatAuthChannelRequest()`，重发同一条命令 3 并重新认应答。
- core:session：`WirelessTimeouts.reconnectRetryMillis`（默认 8 秒）、被拒后重问、总时限不后推、重问次数封顶 5 次。
- 文案：`wireless_hint_confirm_on_phone`、`wireless_end_not_trusted` 改成实情；结束原因改成「手机上一直没同意」。
- 版本号 40210 / 0.2.10-android4。

## 0.2.9-android4（2026-11-25）车机主动连手机：设置页可以自己指一台手机来连

0.2.8 解决了「车机主动回连时手机要输码」这件事，但那条路还有三道门槛挡在前面：只有**用无线连成功过**的手机才会被拨
（记录只在投屏开始时才写下），信任库里一台手机都没有时整条回连都进不去，读不到手机蓝牙名时干脆放弃。
结果在「只通蓝牙音乐 / 蓝牙共享、从来没连成功过」的车机上，0.2.8 的补丁其实用不上。这一版把这三道门槛拆掉。

- 设置 → 连接方式 → 新增「让车机连这台手机」：列出车机蓝牙里**已配对**的手机点一下就拨，也可以手填手机蓝牙地址。
  这是车主明确点的，不看「连成功过的手机」记录、不看「自动连接手机」开关，所以第一次连的车机也能走这条路。
- 无线：车机主动回连不再要求信任库里有手机（那只对「等已配对手机回连」有意义）；读不到手机蓝牙名时用
  `Phone-XXXX` 占位标签继续拨，不再直接放弃。手机要求输码时，连接码照旧显示在车机屏幕上（0.2.8 的能力）。
- 设置页点「让车机连这台手机」时缺权限会先申请，给齐了自动补上这次拨号；拨号前先回到首页，进度和连接码都在首页看。
- 版本号 40209 / 0.2.9-android4。

## 0.2.8-android4（2026-11-25）车机当客户端时也能首次配对：屏幕上显示连接码

有些车机的蓝牙协议栈不让第三方应用开 RFCOMM 服务端（扫码那条路），但**车机主动连手机的蓝牙服务是通的**。
以前这条路只能连已经配对过的手机：手机不认这台车机、要求输码时，车机没有二维码可显示，只能直接结束、退回扫码——
在服务端被禁的车机上就是死路。这一版补上了最后一块。

- 无线：车机主动回连时，手机要求输码配对（第一次连这台车机，或手机里删过它）不再结束，而是把 6 位连接码
  **直接显示在车机屏幕上**，请车主在手机上输入，认证照常往下走（`WirelessEvent.PinCodeRequired`）。
  于是「服务端被禁 + 手机没配对过」这种组合也能连上，不再只能插数据线。
- 无线：连接码显示一次就够，手机重发握手不重复提示；认证通过或开始收尾时清掉。
- 界面：这种情形下说明文字改成「手机要求配对：请在手机上输入下面的 6 位连接码」，比原来的「正在配对…」明确。
- 版本号 40208 / 0.2.8-android4。

## 0.2.7-android4（2026-11-25）把主线的上游 0.2.7 能力整套搬到安卓 4 分支

主线（main）合并了上游 0.2.7，协议和音频层的修复全在上游。这一版把这些能力搬进 minSdk 16 的安卓 4 分支，
同时保留本分支自己的低版本车机适配。安卓 4.1～7.x 的车机第一次能用上和安卓 6+ 主线同样的协议/音频实现。

- 投屏协商宽容化（整块取自上游 `core/hisight`）：手机多选没声明的音频/媒体能力、输入功能、扩展媒体、事件、
  版本号、加密方式时照常接受并记一条说明，不再直接拒绝；RTSP 容忍缺头部结束空行、裸 LF、`Date` 带时间、
  `GET_PARAMETER` 没有结尾空行。鸿蒙 3.0/4.x 与部分国产手机因此能进到投屏。
- 认证：手机重发设备握手时车机重新应答（上游 `622e764`），不再把重发当成协议错误。
- 声音：控制连接上的声音改用上游 `ControlChannelAudio`，取代本分支自写的 `PrivateAudioFrames`。组头认 14 和 18
  两种（鸿蒙 3.0 用 14 字节组头，4.x 用 18 字节），按流号/路号分路，导航和音乐不再混在一条流里。
- 声音：手机应答了 SETUP 却一直不连音频数据端口、声音持续从控制连接送来时，自动改用 UDP（`AudioTransport.UDP`
  执行层 `BindUdp` 补齐），并把这类手机记进设置，下次连接直接用 UDP。
- 声音：无线时音乐和导航多垫 300ms（`AudioTuning.withCushion`），车机扫描 WiFi 导致投屏信道停 0.1～0.3 秒
  时不再断音；播视频时音乐改用薄缓冲，避免音画不同步。
- 声音：拆包识别放宽到允许第一个 RTP 包之前出现内容不是 RTP 的帧（上游 `MAX_LEADING`），部分手机的私有头不再
  导致整条连接认不出分帧。
- 无线：新增「车机自带热点」方式（设置 → 连接方式）。安卓 4.x～7.x 反射调 `setWifiApEnabled` 成功率低，
  改用车主自己在车机设置里开好的热点，填热点名和密码即可；这一项开着时不再自己开热点，也不会把车机 WiFi 挤断。
- 无线：点「开始无线连接」时，如果最近连成功的那台手机蓝牙正连着车机，车机同时去拨它（谁先连上走谁），
  不再只能干等扫码。拨通了但手机没跟着连时自动退回只等扫码，不会来回重复。
- 无线：手机插着数据线时不再自动拨手机，避免和刚开始的有线同时进行。
- 无线：热点对象不再主动关闭，只留着到进程结束（系统回收旧热点对象时会关掉当前的热点，把正在投的连接掐断）。
- 无线：热点网卡识别加了「车机 WiFi 地址排除」和「链路本地地址反推 MAC」，安卓 13+ 上能读到系统回报的实际
  频率和 BSSID；安卓 4.x～7.x 仍按原逻辑推测。
- 画面：新增「界面大小」100 / 85 / 75 / 65%（设置 → 画面）。声明的 DPI 按百分比缩小，同一屏放得下更多内容，
  画布和码率不变。
- 连接：收尾和建视频解码器加锁（`decoderLock`），执行器关闭超时被强行放弃时不会再漏掉一个解码器。
- 连接：每个监听接受过一条连接后，之后再连进来的立刻关掉并记日志（前 3 条），不再出现「连上了但不响应」。
- 连接：手机点投屏界面上的「车机」图标时回车机桌面（`CarHome`），连接、声音、方向盘按键照常；刚连上时
  手机紧跟的那次暂停按启动竞态忽略。
- 修复：`DmsdpSession` 遇到拆不开的文字消息时跳过而不是让整条连接报错。

## harmony4.2-NEXT-0.2.0（2026-11-24）蓝牙监听多开法 + 自检

- 无线：开蓝牙监听失败时不再只报一句「Error: -1」。安卓 4.4 的 `bindListen()` 把四种失败（服务没绑上、跨进程失败、系统拒绝、读通道号失败）共用一个返回值，分不出原因；现在依次试「不加密 / 只加密 / 加密+认证」三种开法，有的车机只拒第一种。日志里会记下每种开法的报错、车机蓝牙现状（开关、用户号、已配对台数、蓝牙服务有没有绑上），以及「按通道号开监听」的探针结论。
- 无线：失败时的界面提示改成「车机不让本应用开蓝牙监听通道」，并提示导出日志，不再只显示系统原文。
- 设置 → 诊断 新增「蓝牙自检」：不连手机，直接把三种开法各试一遍再探针一次，结果直接弹窗显示，用来判断这台车机到底给不给第三方应用开 RFCOMM 服务端。
- 修复：`tools:btprobe` 探针应用因主分支 minSdk 降到 16 而编译失败（Compose 要 21），改成自己的 minSdk 21。

## harmony4.2-NEXT-0.2.0（2026-11-24）

- 诊断日志：日志固定写在应用私有目录 `/data/data/io.github.gcbond.openhc/files/openhc-diagnostic.log`，车机的文件管理器和别的应用都进不去。设置 → 诊断 里新增「导出到文件夹」和「分享」：安卓 4.4 起用系统的「另存为」界面自己挑目录（U 盘、内部存储都行，不用存储权限），安卓 4.1～4.3 没有这个界面、直接落到 `/sdcard/OpenHC/`；「分享」可以直接发微信、蓝牙、邮件。「查看连接日志」对话框里也显示日志的完整路径。
- 诊断日志：超过 512 KB 时改成只丢掉前面一半（保留最后 256 KB）。以前是整个文件删掉重来，一次会丢光历史日志。
- 修复：`FileTrustStore.writeAtomically` 在 Windows 上改名覆盖已存在文件会失败（`File.renameTo` 在 Windows 不能覆盖），导致单元测试失败；现在改名失败且目标存在时先删旧文件再改名。安卓是 POSIX 语义，走不到这条分支。

## harmony4.2-NEXT-0.2.0（2026-11-23）

基于上游 0.2.0 的衍生版，额外支持鸿蒙 4.2 手机和安卓 8.0 以下的旧车机。上游 0.2.0 的全部改动都在。

- 声音：鸿蒙 4.2 不连数据端口，把 PCM 直接灌在控制连接上（`##` 私有帧）。现在能认出来当裸 PCM 放，投屏的同时有声音。以前这些包被当成「认不出的二进制」丢掉，表现是画面正常但一点声音都没有。
- 声音：`##` 私有帧里 `0x0301` 是组头，前面 24 字节是元数据（`0x2012 = 8210`，正好是同组 6 包的长度之和），剥掉后再放；不剥会每 42.5ms 把元数据当声音播一次，听起来是「有规律的咔、咔」。
- 声音：字节流跨包连续（一组 6 包纯音频 8186 字节，`8186 % 4 = 2`），`0x0303` 那个 1210 字节包的尾巴 2 字节是下一个采样的前半，留到下一包拼上，不再按包各自裁掉。
- 无线：热点适配下探到安卓 4.1。安卓 8.0 起用公开的 `startLocalOnlyHotspot`，更早的用反射 `setWifiApEnabled`（安卓 6.0～7.1 还要「修改系统设置」权限；安卓 4.1～5.1 只要安装即授予的 `CHANGE_WIFI_STATE`）。不再按版本号硬判，改由运行时反射探测决定。
- 无线：蓝牙地址多路探测。安卓 6.0 起 `getAddress()` 恒返回 `02:00:00:00:00:00`，改成先反射 `BluetoothAdapter.mService.getAddress0()`（鸿蒙 4.2 上实测只有这条对），再查系统属性，最后才用公开接口；都读不到就让用户手填，手填优先。
- 无线：起不来时界面直接说缺什么权限、去哪儿开，不再只在日志里留一句。
- 设置 → 诊断日志：车机不让读 `adb logcat` 时，关键日志也写一份到应用私有目录，界面上能看、能清空。
  `adb shell run-as io.github.gcbond.openhc cat files/openhc-diagnostic.log > 文件N.txt`
- 协议：HISIGHT / DMSDP 放宽解析，兼容鸿蒙 4.2 的报文差异（头部结束空行可有可无、不认识的能力参数名跳过、厂商字段允许空串、OPTIONS 可跳过、未匹配 CSeq 的请求一律回 200）。
- 修复：合并上游 0.2.0 时把 `looksLikeText` 的判据改宽了（只看首字节大写 + 含空行），导致鸿蒙 NEXT 的二进制块被当成文本解析，报「设备控制连接网络错误（读失败：SocketException: Software caused connection abort）」。现在要求首行是「方法名 + 空格 + 目标」或 `DMSDP/1.0` 开头，并补了测试锁住。

已知限制：安卓 4.x 装不上（界面是 Compose，`minSdk` 是 23）。实测安卓 7.0 车机可用。

## 0.2.0（2026-11-22）

- 无线：新增「自动连接手机」（设置 → 启动，默认开）。手机蓝牙连上车机、或打开 OpenHC（含开机自动打开）时，车机主动去连用无线连成功过的手机，不用扫码；手机热点关着时手机上不用点，开着时手机会问一次要不要关热点。OpenHC 在后台时要自己弹出来，需要悬浮窗权限。取代原来的「无线自动回连」开关，车机不再等手机回连、不再发蓝牙广播。
- 无线：升级后要先扫码连一次，之后上车才会自动连（只连用无线连成功过的手机，只插线用的车主不受影响）。
- 开机自动打开：没开「插线时不再弹窗」时先等插线，连成功过的手机蓝牙连上车机就改走无线；开机静默连接时无线在后台待命。
- 设置 → 启动：比亚迪车机上可以直接打开「选择禁止后台启动项」。不把 OpenHC 的开关关掉，开机自动打开和自动连接手机都不生效；每次更新安装后比亚迪会把它重新打开。
- 设置页：说明文字收进标题旁的「?」，点开才显示。
- 修复：无线网络拥塞时手机会整批丢帧，车机这边原来会直接断开，现在不再断开。
- 修复：连上后放音乐时偶尔几秒内就断开（提示「控制消息缺少头部结束的空行」）。
- 包含 0.1.1 测试版的改动：设置 → 声音可以分别指定导航声道和音乐声道。
- 只在一台比亚迪安卓 10 车机和一部纯血鸿蒙手机上测试过；其他车型、安卓系统的手机上的问题作者无法复现和修复，建议有能力的朋友自己调试。

## 0.1.1 测试版（2026-11-21）

预发布，还没在实车上验证；稳定使用请继续用 0.1.0。

- 设置 → 声音：可以分别指定导航声道和音乐声道（自动或 1～20 号，编号同 DiPlay），带试听（[#2](https://github.com/GGBondLab/OpenHC/issues/2)）。

## 0.1.0（2026-11-20）

第一个预览版。

- 有线：USB 数据线投屏；画面、多指触摸、声音（导航播报走车机的导航音量）、方向盘按键；第一次输连接码，之后免码回连。
- 无线：车机开热点，扫码首次连接；之后手机靠近车机会自动发现，免码回连；可选「手机蓝牙一连上车机就开始等手机」。
- 设置：帧率、清晰度、全屏显示、只用数据线连接、插线时不再弹授权框、开机自动打开、无线结束后恢复车机 WiFi。

已知限制见 [README](README.md#状态)。
