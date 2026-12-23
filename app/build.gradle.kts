import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) file.inputStream().use { load(it) }
}

// 发布签名：密钥不进仓库。环境变量 OPENHC_SIGNING 或 local.properties 里的 openhc.signing 指向一份配置文件
// （storeFile、storePassword、keyAlias、keyPassword）；都没有时正式包不签名，调试包照常用调试密钥。
val signingProperties: Properties? = (
    providers.environmentVariable("OPENHC_SIGNING").orNull
        ?: localProperties.getProperty("openhc.signing")
    )
    ?.takeIf { it.isNotBlank() }
    ?.let { path -> Properties().apply { file(path).inputStream().use { load(it) } } }

// 连接参数（openhc-identity.json，格式见 docs/identity.example.json）：不进仓库，构建时从本机目录打进 assets。
// 环境变量 OPENHC_IDENTITY_DIR 优先，其次 local.properties 的 openhc.identity.dir；都没有就不打包，装上后首页提示缺少。
val identityFileName = "openhc-identity.json"
val identityDir: File? = (
    providers.environmentVariable("OPENHC_IDENTITY_DIR").orNull
        ?: localProperties.getProperty("openhc.identity.dir")
    )
    ?.takeIf { it.isNotBlank() }
    ?.let { file(it) }
    ?.also { dir ->
        val names = dir.listFiles()?.map { it.name }?.sorted()
        require(names == listOf(identityFileName)) {
            "连接参数目录 $dir 里必须只有 $identityFileName（实际：$names），防止把别的私有文件打进安装包"
        }
    }

android {
    namespace = "io.github.gcbond.openhc"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "io.github.gcbond.openhc"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        // 这个分支是上游 0.3.0 的全套协议/音频能力 + 安卓 4.1～7.x 车机适配（minSdk 16）。
        // 主线（main）是 0.3.0-android6（minSdk 23，versionCode 400）。
        //
        // versionCode 用三位数：首位 3 = 安卓 4 分支，后两位跟主次版本号走 —— 0.3.2 就是 302。
        // 日常打包（没发 Release）这个号不变；只有正式发 GitHub Release、版本号往上走时才跟着改。
        // 0.3.2 起：「首页显示『快速连接』」做成设置项、默认开着（之前按钮一直在，没有开关），
        // 首页两个按钮照上面两张连法卡片的宽度排：宽屏并排各占一半、左右边线和中间缝隙都压在卡片上，
        // 窄屏（卡片上下排）按钮也上下排、各自满宽。
        // 0.3.3：数据口备用设置号从描述符里数出来（安卓 4.x 上 getAlternateSetting 不可用，
        // 以前写死成 0，把数据口切到没有端点的设置，bulkTransfer 一直立刻返回 -1）；
        // 用户态协议栈的断链判定补上启动宽限和持续时长，判死前先试一次把接口抢回来。
        // 0.3.3（306）：USB 写挪到独立线程（bulkTransfer 同步、原来占着协议线程，OUT 端点一忙就把
        // 读帧和保活全堵住 → 画面卡、保活判死自己断）；读缓冲改成复用（以前每帧新建 64KB）；
        // 断开时记下原因（RST / 重传耗尽 / 挥手 / TIME_WAIT）。
        // 0.3.3（305）：设置里加「记录连接日志」开关（默认开）。关掉后文件不写、logcat 也不打，
        // 协议线程上每秒几十上百条日志的开销全免；顺手把逐帧日志改成只打前 20 帧、
        // 诊断日志复用同一个输出流（以前每行 open/close 一次文件）。
        // 0.3.3（313）：HandlerThread.quitSafely 是 API 18 才有的方法，安卓 4.2.2 车机上直接调会
        // NoSuchMethodError 闪退；统一收进 PlatformCompat.quitThread（低版本退化成 quit()），
        // 补上 CarHotspot、WifiDirectGroup 两处漏掉的版本判断。
        // 0.3.3（315）：首页「快速回连」默认改成关闭（不少车机拨不通，留着容易被误点）。
        // 0.3.3（316）：文案「快速连接」→「快速回连」（拨的是上次连成功过的那台，叫回连才准）。
        // 0.3.4（317）：版本名跟主线对齐成 0.3.4-android4（这一版的内容就是 0.3.4 那一套）。
        // 0.3.4（318）：修「总是 TUN」档点「授权 VPN（必须）」不弹系统授权页（continueStart 里补上
        // VpnConsent.request）；认证失败 NotTrusted 不再被「这次插入已经用过，要拔线重插」盖住。
        // 314：设置里加「有线连接方式」三档——自动（默认，有 VPN 授权走 TUN，没有降级到用户态协议栈）/
        // 总是 TUN / 总是用户态协议栈。车机上常开代理（Clash 之类）时选「用户态协议栈」，两者不抢 VPN。
        // 0.3.5（320）：微信语音期间控制连接和数据连接在送同一份声音，两个播放器各放一遍（糊、闷、像被压住），
        // 数据连接在送时丢掉控制连接那一路（ControlAudioSupersede）；播放器放空恢复时补 flush，
        // 修「同一句话重复播好几遍 / 抢拍」。
        // 0.3.6（321）：「自动连接手机」从开关改成四选一——自动 / 车机客户端模式（默认）/ BLE 广播 / 关闭。
        // 「自动」按车机是否支持 BLE 广播分流；车机客户端模式＝应用启动/回前台就按记住的通道号拨上次那台手机；
        // 关掉正在等广播的 AUTO 会立刻收手。旧布尔键 connect_on_bluetooth 保留做迁移（开→车机客户端，关→关闭）。
        // 首页「快速回连」默认改成开。另修：GM-W（5.1 / API 22）点快速回连闪退（getAchievableFrameRatesFor 是
        // API 23 才有，抛 NoSuchMethodError 把连接线程带崩）。
        // 0.3.6（322）：安卓 4.x 数据口备用设置改用 USBDEVFS_SETINTERFACE ioctl 切换（JNI 垫片，
        // platform/native/usbioctl.c）。原标准请求切法手机照做、内核端点表不更新，bulkTransfer 全部
        // 0ms 返回 -1（4.2.2 车机实测）；垫片里 ioctl CLEAR_HALT/GET_INTERFACE 一并接上，垫片不可用时
        // 仍退回标准请求。jniLibs 改为解压安装（API < 23 只能从磁盘加载 .so）。
        // 0.3.6（323）：4.2.2 车机性能优化——安卓 5.0 以前的 4.x 车机自动帧率按 30 帧封顶
        // （原来按屏幕 60Hz 声明 60，解码器输入缓冲长期占满：滑动不跟手、音乐被拖断续）；
        // 安卓 5 以前有线连接媒体/导航多垫 100ms、音轨缓冲 40→60ms，减少音乐卡顿。
        // 0.3.6（324）：4.x 的统计日志改成按时间记（原按 tick 数：8ms 轮询 × 每 5 tick 一行，
        // 实际每 40ms 写一次盘，反过来拖慢解码线程；现在 5 秒一行，和高版本一致）。
        // 0.3.6（325）：4.x 解码线程提到显示优先级；统计快照从每 tick（8ms）一次改成每秒一次，
        // 减少 Dalvik 上的对象分配和 GC 压力。
        // 0.3.6（326）：「播一会儿就死」防内存：开 largeHeap；4.x 视频帧缓存上限 16→8MB；
        // 统计日志每 5 秒带一行 Java/native 堆水位，被系统杀时也能从死前日志看出是不是内存涨。
        // 0.3.6（327）：4.x 有线音乐抗卡顿——垫底 100→250ms。实车日志（2026-12-07）显示手机切应用、
        // 开音乐时供数成段断 300～400ms，100ms 垫底 30 秒放空 15 次；垫 250ms 让断供被缓冲吸收。
        // 同版：①配对不再丢——4.3 及以前的系统重装 APK 后从外置备份恢复信任库；信任库里存有配对时的
        // 本机身份时沿用它的 deviceId（蓝牙地址来源变了也不让手机重新配对）；②切走界面再回来时如果手机
        // 还想要媒体焦点就自动重新申请（之前被别的应用抢走焦点后告诉手机「停下」，回来不会自己接着放）。
        // 0.3.6（328）：免码回连被手机以验签失败（17）拒绝的排障版——认证诊断（身份来源、公钥指纹、免码
        // 请求字段、消息码）改为写入诊断文件；本机身份一律沿用已存的配对身份（自报身份与签名公钥同源）；
        // 手机在免码请求里自报的认证身份参与验签；每次被 17 拒绝后自动换下一种签名原文拼法（共 4 种，
        // 只影响免码回连，轮完回到原生拼法）。
        // 329：读不到车机蓝牙地址时不再发 02:00:00:00:00:00 占位值，改用由安卓 ID 推出的固定代用地址
        // （本地管理位为 1，每次连接相同）；配对身份（deviceId）贯穿 carInfo、控制通道握手和认证签名，
        // 免码回连时手机看到的车机身份与配对当时完全一致。
        // 330：4.2.2 车机性能优化——①投屏页不再每份状态变化都重建 FrameLayout 重挂 SurfaceView
        // （开始投屏时解码器/会话/画面尺寸连着变，Surface 被反复销毁重建，黑闪、白解一段码）；
        // ②同一轮里的多次状态变化合并成一次重画；③二维码按内容缓存，不再每次重画都重新编码；
        // ④启动时的蓝牙环境诊断（起 getprop 进程、读系统节点）挪到后台线程，冷启动不再等它。
        // 331：①删掉早先的「BLE 广播被动回连」和「补全手机蓝牙配对」两套功能（这台 4.2.2 车机不支持
        // BLE 广播，文档里早写明了不再自动进入，代码却还留着；自动连接只保留车机主动拨号一种，
        // 旧设置里的 AUTO/BEACON 读到即按「车机客户端模式」算）；②首页分区增量渲染——把整页
        // removeAllViews 重建改成固定五个区（顶栏/身份提示/横幅/卡片/页脚）各自按内容签名判断，
        // 连接过程中每次状态变化只重建真变了的区，滚动位置也不再抖。
        // 332：连接时少点「允许」——「插线时不再弹窗」改成默认开（USB 过滤器别名默认启用）：第一次插手机时
        // 系统框里才有「默认使用」勾选框，勾过以后插线自动打开并连接、不再弹授权框；以前默认关，系统框里
        // 没有勾选框，每次连接都要在手机切换成 USB 网卡前后各点一次「确定」。VPN 授权不受影响（默认走
        // 用户态协议栈，不弹 VPN 授权）。
        // 333：治音乐卡顿/断流、切屏幕卡顿——4.2.2 有线垫底 250→350ms，播放器接连放空再自适应加厚
        //（最多 +600ms）；用户态栈的接收/协议线程提优先级（界面重绘、解码不再把音频数据挤迟到）；
        // 视频送帧队列 8→16 帧，手机切屏幕的突发帧不再整队作废等关键帧（画面不再一卡两秒）。
        // 334：断线自动重连——发过 carInfo 的会话被手机意外结束后（USB 网卡消失、手机没切过来、手机先断
        // 控制连接），手机还插着就按 8/15/30/45/60 秒自动再发 carInfo，最多 5 次，不用等车主发现断线再
        // 手动拔插或点「立即重试」；自动重试等切换的上限 30 秒（正常 1～4 秒就切过来）。拔线重插的路子
        // 照旧，用户点「停止」后不再自动重连。
        // 335：手机放弃切换时不再干等——发过 carInfo 后手机断开又退回普通状态并稳住 3 秒（切换没做成，
        // 实车日志里 2 分钟出现两次），立即结束并按自动重连再发 carInfo（约 8 秒后），不再干等 90 秒；
        // 正常切换断开 1～2 秒后直接以 USB 网卡出现，不受影响。
        // 336：合并上游 android4 分支 0.3.7（322）与 0.3.8（323/324）的全部改动：
        //   1) 虚拟 Modem 通话音频（服务声明 256/512、VirtualModemSession 双方向 UDP 会话、
        //      Codec 按 paraValue 解析（0=AAC）、sendMicAudio 通话中跳过媒体麦克风 TCP 前置检查）；
        //   2) 通话中车机音量键改调 STREAM_VOICE_CALL（CallVolumeGate/CallVolumeKeys + MainActivity）；
        //   3) 语音助手低版本用途退回 USAGE_MEDIA，且只在助手声音另有单独一路时才压低媒体（小艺不再被压到三成）；
        //   4) 快速回连：记住的通道号连上没握手就被手机关掉 / 握手中出错时继续扫描并发
        //      RememberedChannelStale 清号；撞系统服务通道被拒不再结束整轮扫描；
        //   5) 无线连接开始前补申请录音权限（决定虚拟 Modem 能否声明）。
        // 337：断线自动重连不再放弃——原来最多重试 5 次（8/15/30/45/60 秒），用完只能拔线重插；
        // 实车日志里第 5 次还没到期车主就以为「不会自己连了」。现在过完表后固定每 60 秒一直试，
        // 直到用户点停止；等待期间手机重新出现（USB 接入）立刻提前重试（距上次结束不足 3 秒的除外，
        // 避开手机自己的收尾）。等重插阶段的标题从「请拔线后重插」改成「连接已断开」，说明会自动重试。
        // 同版修启动黑屏：主题窗口背景从纯黑改成品牌深色 + 居中图标（分层 drawable，4.1 起可用），
        // 冷启动慢（Dalvik/MultiDex）时不再是一片黑；日志里加「界面已创建/首帧已绘制（自进程启动 X ms）」。
        // 338：治「听着音乐突然断一下」（2026-12-09 实车日志）：手机在导航播报时把媒体暂停约 1 秒、
        // 之后约 2 倍速补发，补发量顶穿缓冲上限就从最旧丢掉一大段（一次 2.3 秒）。三处改动：
        //   1) 多声道分流默认关——手机把导航混进音乐一路送、自己压低音乐，不再暂停媒体（根因）；
        //      想要导航走车机导航声道可在设置里重新打开。2) 4.x 有线垫底 350→650ms（起播约 730ms），
        //      并给媒体突发上限加宽 2.5 秒，补偿的整段都播出来、不再跳过。3) 自动重连首档 8→5 秒、
        //      封顶 60→30 秒，断开后恢复更快（配合 337 的持久重试与提前重试）。
        // 339：蓝牙地址自动获取（2026-12-09 实车：车机蓝牙一直「关着」，所有来源都读不到地址）：
        //   1) 首页「打开蓝牙」不再拉起会一直转圈的系统确认框，直接调系统开关（4.x 的 BLUETOOTH_ADMIN
        //      安装即授予、不弹框），最多等 6 秒，成败用 Toast 告知。2) 开始无线连接时如蓝牙关着，
        //      先在后台自动打开再继续。3) 设置页「自动读取本机蓝牙地址」也先自动开蓝牙再读候选。
        //      打不开（车机蓝牙由另一个模块管）时如实说明：无线用不了，数据线不受影响。
        // 340：设置页「蓝牙自检」升级为「蓝牙诊断」：一键查车机蓝牙开关（尝试直接 enable 并记时间线）、
        //   地址的全部来源候选（含不可用的）、已配对设备、名字像蓝牙的系统属性、RFCOMM 监听自检，
        //   逐行写进诊断日志（标签 OpenHC-BtDiag）；无线连不上时车主导出日志即可离线判断卡在哪一步。
        // 341：针对「手机端主动结束投屏」：断开后的界面提示改为可操作说明（手机锁屏/省电是常见原因，
        //   建议把 HiCar 设为允许后台活动、关省电），并修掉蓝牙自检里「去蓝牙音乐唤醒」的误导提示
        //   （实测比亚迪车机安卓蓝牙由独立模块管理，无线用不了）。
        // 342：针对「连一段时间后导航和音乐全都不出声，画面却一直正常」（2026-12-09 18 点实车日志：
        //   手机端 HiCar 声音管道在音乐开播后几分钟整场停送——两次都停在停用手机约 1 分钟后，来电铃声
        //   也没有，随后手机 HiCar 卡死、重连全部失败；车机侧视频 27 分钟零丢帧、无错误）。手机端车机
        //   修不了，车机这边做两件事：1) 停送监测——手机还拿着媒体/导航焦点（没放弃）、却连续 20 秒收不到
        //   新声音包时，弹提示教车主在手机上恢复（暂停重播/断开重连/重启手机），并写诊断日志；用户
        //   自己暂停声音（手机放弃焦点）不会误报。2) 「等待手机切换」提示补恢复步骤：点亮屏幕、打开
        //   HiCar 应用后再插线，多次没反应重启手机。
        // 343：复核同一份日志后推翻「手机卡死」的结论——停送后手机仍在照常发焦点消息（音乐长期、
        //   导航播报短暂压低）、照常报来电状态，车机也从没让它暂停过（整场没有一条 LOST/DUCK）；
        //   真相是「手机要着焦点、却一包音频都不再来」，画面/触摸/连接全程正常。车机无法断定手机
        //   内部原因，但可以主动自救：停送监测升级为分级处理——沉默满 20 秒起每隔 20 秒自动重发一次
        //   音频 SETUP（SpeakerSession.retrySetup，复用手机重复触发时重发 SETUP 的既有流程），最多
        //   3 次，把手机推流通道重新拉起来；能自己恢复就不打扰用户，重发过还没恢复（40 秒）才弹提示。
        //   提示文案加关键一问「手机是不是在自己响」：手机在响＝音频被切回手机本机，切回 HiCar 即可；
        //   手机也不响＝推流通道问题，暂停重播或重启手机。有线、无线都接上这条自救链路。
        // 344：修诊断日志的时间戳错乱（v343 实车日志里出现 18:22:021、19:55:015 这种三位秒）：
        //   DiagnosticLog.writeLine 原来在锁外调用共享的 SimpleDateFormat.format，协议/音频/焦点/界面
        //   多线程并发 format 非线程安全的 SimpleDateFormat，秒数被挤成三位。format 挪进 synchronized
        //   锁内（与文件写入同一把锁），导出文件名的 nameFormat 同样加锁。只影响日志可读性，不影响功能。
        // 345：合并上游 android4 分支 0.3.9（325，2026-12-15）的中转模式——设置页多「运行模式：车机/中转/接收」：
        //   中转端照常连手机 HiCar，但本机不解码、不放音，把 H.264 和声音经 TCP（39100 画面 / 39101 声音 /
        //   39102 控制）转发给另一台安卓设备显示播放，触摸和按键回传；接收端只解码播放。默认仍是「车机」，
        //   原来的单机投屏一点不变。中转不解决手机端主动断线和声音停送（那两件事出在手机侧）。
        // 346：诊断与体验补强——闪退堆栈额外落一份到 /sdcard/OpenHC/（闪退后应用起不来，界面上的「导出日志」
        //   点不了，私有目录里的那份车主也拿不到）；界面与投屏 Surface 的生命周期写进诊断日志；声音每半分钟
        //   记一行各路的队列/延迟/丢帧/放空（停送期间也有快照）；新增视频停流监测（手机多久没再送新帧，只记日志：
        //   协议里没有「请求关键帧」的消息，重启解码器只会让画面从「停在最后一帧」变成黑屏）；设置页新增分辨率
        //   档位（默认「自动」= 屏幕实际尺寸，老行为不变）、配对身份的导出/导入、VPN 授权状态与「去授权」、
        //   主题跟随时间；按钮最小高度 48dp；首次发现「把手机的声音放到车机上」被关着时提醒一次。
        // 347：针对比亚迪 MX9A0（安卓 4.2.2）这台车机的适配——蓝牙地址新增「不依赖蓝牙服务」的来源
        //   （ro.bt.bdaddr_path 指向的文件和几个通用地址文件、比亚迪一类车机的属性名、Settings 里多几个键），
        //   这台车机的安卓蓝牙永远打不开，原来的来源全靠蓝牙服务；蓝牙诊断在蓝牙关着时也照读这些来源，
        //   并说明「读到了地址无线也用不了」；设置页「自动读取」先直接读、没值才试着开蓝牙；新增设备信息卡
        //   （型号、系统版本、屏幕、解码器、系统里名字像版本号的属性，含车机「设置 → 版本」那几行），每次启动
        //   自动写进诊断日志。解码器能力探测仍按老办法（4.x 查不到就封顶 30 帧），只把系统清单里声明的尺寸和
        //   帧率记进日志，不改默认行为。
        // 348：蓝牙数据采集——「蓝牙诊断」扩成一次完整的采集：每个地址来源逐个读一遍并记下读不到的原因
        //   （没有这个属性 / 有属性但值是空的 / 文件不存在 / 没权限 / 蓝牙服务没连上），原来只记「读到了什么」；
        //   另加车机自己的蓝牙模块相关属性与设备节点、蓝牙相关目录、进程、系统服务、dumpsys，以及全部系统属性
        //   原文（不再靠猜厂商把地址放在哪个属性里）。没有安卓蓝牙适配器时也照常采集。只写诊断日志，不改任何
        //   连接行为。
        // 349：切后台回来不再干等 + 投屏层诊断落盘——画面窗口回来后手机仍不送帧时补发一次 PLAY 请它接着推流
        //   （只是请求，手机不应答或拒绝都不影响现有连接）；投屏层的诊断落盘（手机发的 PAUSE/PLAY 等触发原来只进
        //   logcat）；首页提示声音被关掉并可一键打开；自动重试等手机切换的窗口 30→45 秒。
        // 350：撤掉 349 里「插 USB 蓝牙适配器」那条路（车主不需要）——蓝牙起不来时的提示不再建议插适配器，
        //   「蓝牙诊断与采集」里也不再列 USB 设备；「安卓蓝牙的底子」这一段保留，只用来说明无线为什么用不了。
        // 351：撤掉首页「声音被关掉」的提示（车主不需要）；自动重连的第一档 5→3 秒（手机锁屏后自己断 USB，
        //   车机这边早点再发 carInfo）。
        // 352：有线收尾时真的把 TEARDOWN 和各条连接的 FIN 发给手机（以前直接掐链路，手机那边连接悬着，
        //   拔线重插之前不再理会 carInfo）；会话层 / 设备会话层的诊断落盘；关连接的日志带上是哪条业务；
        //   手机重复连一条已经用过的监听时直接关掉并记一条。
        // 353：修 352 的回归——用户态协议栈把已经 accept 过的连接在每次 tick / 收数据后重新排进 accept 队列，
        //   同一条连接被交了两次，第二次命中 352 新加的「重复连接直接关掉」，把唯一一条控制连接关了，
        //   每次都在 5 秒后报控制通道握手超时。acceptTcp 现在标记 acceptDelivered 并移出 pending；
        //   UsbSocketRunner 对「监听上一条还开着又来一条」也直接关掉新来的（和内核版一致）。
        // 354：借鉴 DiPlay（shihabal3amri/DiPlay）有线 USB NCM 的做法——用户态栈的收、发、协议三条线程都申请
        //   音频优先级（原先收在 DISPLAY、发没提），启动时把实际生效的 nice 读回来记一行（pump=in/out/proto，
        //   被拒带 refused）；新增每 5 秒一条的链路窗口统计（链路统计：出向写耗时/没收下的写/队列丢弃，入向
        //   读字节/帧数/读超时/读出错/读间隔，windowMs）和链路结束时的合计行。只写诊断日志，不改传输行为和界面。
        // 355：针对 2026-12-18 晚上两次断开（手机侧 DMSDP 设备控制连接报 Recv failed ret:-110 后先 RST 控制连接，
        //   再过 20 多秒发 TEARDOWN 结束投屏；车机侧链路统计全部正常）——用户态协议栈收到不带数据、序号比期望小的
        //   纯 ACK（对方的 TCP 保活探测，seq = 期望序号 - 1）时回一个 ACK（标准做法，以前不回）；控制连接关闭时
        //   多记一条 ControlLastActivity（最后一次收到手机、最后一次发给手机各是多久前）。
        // 357：只留本车（MX9A0，安卓 4.2.2，有线走用户态协议栈）用得上的上游改动（GGBondLab/OpenHC 11-26 ～ 12-18、
        //   LinkeZhang/OpenHC 410）——VideoDecoder 解码线程提到画面级紧急；AudioFocusPolicy：媒体还在出声先不放（手机
        //   播报前常先发放弃媒体焦点）、短暂的一路停声 500ms 就放（手机不发放弃也放）；AudioPlayer 读头停 250ms 不动
        //   也按放空处理；一路只按（数据会话、路号）找播放器，没带用途沿用原声道（LaneRouteStickiness），修微信语音
        //   一句话重复好几遍。上游 SocketRunner（TUN / 无线用）的 TCP 关 Nagle 与线程优先级改动不搬。
        // 359：导航和音乐分开送（多声道分流）改为默认开，并让它真正可用——向手机声明多音频总线，导航播报单独一路
        //   走车机导航声道；车机按导航用途要「短暂，压低别人」焦点并当成自己引起的，不压低音乐、也不让手机压低
        //   （12-09 分流实车日志里系统通知媒体「可压低」全被吞掉，音乐音量全程没动）。开着时手机在每句播报开始
        //   那阵会停供音乐、导航约 0.8～1.2 秒：4.x 有线在 650ms 基础上再垫 750ms（合计 1400ms）扛过暂停，媒体
        //   突发上限加宽 2500ms 去掉「没在播视频」这个永远不成立的条件（投屏时视频一直在，以前从未生效），
        //   补发约 2.3 秒不再被丢掉。设置页「声音」里多「导航和音乐分开送」开关（默认开；关掉回到 650ms、
        //   手机自己压低音乐）。
        // 360：车主不接受 359 的代价（声音晚约 1.5 秒、导航晚约 0.7 秒）——撤掉分流时多垫的 750ms，4.x 有线回到
        //   垫底 650ms（声音比画面晚约 0.8 秒，与 358 相同），分流仍默认开。分流播报时手机停供、播完 2 倍速补发的
        //   根子在用户态 TCP 接收窗口只有 64KB 且不缩放：USB 网卡往返约 0.2 秒把手机→车机吞吐压在 0.3MB/s 上下，
        //   音乐单路加视频刚好够，分流后两路 PCM 再加视频就顶到上限，手机发送被窗口卡住。按 RFC 7323 加接收窗口
        //   缩放（TcpConnection.WINDOW_SCALE=6，接收缓冲 1MB 通告成 16384，对端最多 1MB 在途），对端 SYN 没带
        //   缩放选项时退回原样（64KB 封顶）。放空自适应加厚上限 400→600ms（650→1250ms，扛最长约 1.2 秒的停供），
        //   作为万一还断的兜底。接受连接时记一行协商到的窗口缩放因子，下次实车日志可核对。
        // 361：插线时少点「确定」——每段授权前先试一次静默授权（UsbSilentGrant：给自己 grantDevicePermission、
        //   把自己 setDevicePackage 成默认应用，只在安卓 4.2～4.4 上试，全走反射、失败只记一行日志），
        //   系统肯放行就不再弹授权框，下次插线连「用哪个应用打开」都不问；原版 4.2 要 MANAGE_USB（签名级），
        //   多半还是被拒，那就照旧走授权框，连接行为不变。设备摘要日志补上设备级子类/协议（系统记「默认应用」
        //   的键的一部分），用来确认普通状态和 USB 网卡状态是不是共用一条默认记录。
        // 362：外置 USB 蓝牙（车主采买了 CSR8510 A10）——车机系统蓝牙应用层开不了监听，无线连接改走自建的蓝牙协议栈。
        //   移植 OpenHC-android4-usbbt 的 platform/usbbt（HCI / L2CAP / RFCOMM / SDP / ATT）+ app/usb 入口：
        //   设置页多「使用外置蓝牙」开关（状态面板：卡在哪一步、认到哪颗芯片、蓝牙地址、是否可被发现），
        //   开着时二维码里的地址、蓝牙监听、车机主动回连、手机连上就自动连接全部走 dongle，不再碰系统蓝牙；
        //   地址由 dongle 自己提供，不用手填。扫码模式不做 BLE 广播（CSR8510 不能同时扫描和广播）。
        //   已在编译和单元测试里验证；实车未验证。
        // 363：切页面再回来不再黑屏几秒（VideoDecoder 停靠：没有占位 Surface 时解码器照样释放，缓存留着继续收帧，
        //   Surface 回来时从缓存里最近的关键帧重放，不等手机的关键帧）；音乐断流之后提前起播（AudioPlayer：
        //   放空后空了 1.2 秒以上才有数据时攒到 150ms 就接着放，不等攒满 730～930ms）。实车未验证。
        // 364：363 里的「提前起播」只管手机停供 1.2 秒以上的那种；手机日志显示每次连上车，HiCar 的桌面地图页
        //   都会冷启动高德（com.amap.hmapp），启动期间手机把音乐会话打断几秒（07:44:25.4 的「别的会话在播」），
        //   另一次只断了 0.7 秒、之后时断时续，这两种 363 都没帮上。现在放空之后一律攒够 150ms 就起播
        //   （接连放空时跟着自适应加厚一起涨）。断流本身在手机侧，车机只能缩短恢复时间。实车未验证。
        // 365：外置蓝牙开关在安卓 4.2.2（API 17）上一点就报错退出的兜底修复。接收器这时插在电脑上、车机上没插也会崩，
        //   所以不只是传输层问题：把设置页开关/面板按钮、异步重画、无线 worker 线程、USB 授权回调与广播、
        //   启动自启、初始化线程、HCI 事件与 ACL 读写线程的未捕获异常（含 VerifyError / NoSuchMethodError 这类
        //   Error）全部收住，出错写完整堆栈进诊断日志并给出状态提示，不再闪退；保证 busy 一定清掉。
        //   另外 UsbDeviceConnection#setInterface（API 21 才有）按版本判断后再调，接收器真插上车机时也不会因此崩。
        //   实车未验证；若仍有报错，导出诊断日志即可看到对应堆栈。
        // 366：根据 v365 实车日志（19:46:00 挂断微信电话后闪退）修四处：
        //   1) 挂断闪退根因：安卓 4.2.2（API 17）的 ServerSocket/Socket 还没实现 java.io.Closeable（API 19 才加），
        //      SocketRunner 收尾把监听 socket 交给 closeQuietly(Closeable) 时运行时强转抛 ClassCastException；
        //      第一次被协议线程接住后，finally 里 closeEverything() 对剩下的监听又抛一次，线程未捕获异常直接带走进程。
        //      改为按 ServerSocket/Socket/DatagramSocket 具体类型重载 closeQuietly、Resource.close 与 runLoop 收尾
        //      每步各自 catch Throwable、terminated.countDown() 保证执行。实车已复现确认。
        //   2) 微信通话中被车机其他应用短暂抢焦点（AUDIOFOCUS_LOSS_TRANSIENT 两次，第二次约 11 秒）把通话静音：
        //      通话进行中（CallPhase.ACTIVE）忽略外部 LOSS_TRANSIENT 的本地静音，LOSS（长期抢走）照旧放弃。
        //   3) 音乐推流中途手机停发媒体包（19:44:21 起，画面正常、焦点未放弃），重发 SETUP 手机已进入推流态不回：
        //      停送自救除重发 SETUP 外，再给手机发一次「暂时失去媒体焦点 → 800ms 后拿回焦点」，促使手机把音频切回 HiCar。
        //   4) 无线执行器异常日志原来只写 logcat（AppLog），导出的诊断文件里看不到根因：改走 DiagLog 落盘，
        //      执行器意外结束时把完整堆栈用 DiagnosticLog.appendAlways 写进诊断文件。
        // 367：修「车机加电后外置蓝牙没加载，要退出重进勾默认+确认才加载」。
        //   AOSP 4.2.2 源码核对结论：requestPermission 从不查「默认应用」表（没临时权限必弹框，在 Application.onCreate
        //   后台弹会被拉起的主界面盖住）；只有 deviceAttached 在 Manifest USB 过滤器匹配且组件启用时，才按已保存的
        //   默认包名静默授权并拉起界面。此前 usb_device_filter.xml 只列了华为/荣耀手机 VID/PID，不含 CSR8510，所以勾过
        //   默认也不生效，重启后临时权限又被系统清掉。grantDevicePermission/setDevicePackage 后台反射要 MANAGE_USB
        //   （签名权限，v364 实测 SecurityException），不能走后台硬写。
        //   改动：新增独立别名 UsbBtAttachAlias + usb_bt_device_filter.xml（CSR8510 2578:1 及标准 HCI 接口类 224/1/1），
        //   不受手机「插线时不再弹窗」开关启停影响；MainActivity 识别出拉起的是 dongle 时只起外置蓝牙、不触发有线插线流程；
        //   ExternalBluetoothBootstrap 改为带前台可见性跟踪与冷却的定时复查：有权限即后台 autoStart，没权限也先复查等系统
        //   默认授权落地，只在界面可见且未点过取消时补弹一次授权框，取消后本次前台不再弹。注意升级安装时系统
        //   handlePackageUpdate 会因新增过滤器清一次旧默认记录，装后第一次确认并勾默认，之后加电全自动。
        versionCode = 367
        versionName = "0.3.8-android4"
        // 方法数超过 64K，安卓 4.x 要用 MultiDex 分包（5.0 起系统自带）。
        multiDexEnabled = true
    }

    sourceSets {
        getByName("main") {
            identityDir?.let { assets.srcDir(it) }
        }
    }

    signingConfigs {
        signingProperties?.let { props ->
            create("release") {
                storeFile = file(props.getProperty("storeFile"))
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            // 代码压缩等协议层稳定后再开；开之前要先补齐保留规则。
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        buildConfig = true
    }

    packaging {
        jniLibs {
            // 安卓 4.x（API < 23）只会从解压出来的 lib 目录加载 .so，不能直接从 APK 里读；
            // 不设这个，装到 4.2 车机上 System.loadLibrary 会找不到 libopenhc_usbioctl.so。
            useLegacyPackaging = true
        }
        resources {
            // BouncyCastle（core:auth 用）和 jspecify 都带了这份 OSGi 清单，打包时重名；安卓用不到 OSGi 清单。
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }
}

dependencies {
    implementation(project(":core:common"))
    // 会话编排：把四个协议层串成一次有线连接，执行器用 java.net，安卓上直接用。
    implementation(project(":core:session"))
    implementation(project(":platform"))
    // 连接状态用 StateFlow 交给界面。
    implementation(libs.kotlinx.coroutines.core)
    // Dispatchers.Main 的实现。只引 core 的话 Main 调度器是 missing，
    // launch(Dispatchers.Main) 会抛 IllegalStateException 直接闪退（安卓 5.1 上实测）。
    // 主线靠 Compose 的传递依赖带进来；本分支不用 Compose，必须显式声明。
    implementation(libs.kotlinx.coroutines.android)
    // 无线连接页显示配对二维码（Apache-2.0）。
    implementation(libs.zxing.core)

    // android4-support 分支：不用 Compose（最低 API 21），界面用传统 View。
    // core-ktx 1.12.0 的 minSdk 是 14，能在安卓 4.1 上跑；activity 用系统 Activity + startActivityForResult。
    implementation("androidx.core:core-ktx:1.12.0")
    // 安卓 4.1～4.4 上支持 MultiDex 分包（72k 方法超过单 dex 上限）。5.0 起系统自带，这个库会自动跳过。
    implementation("androidx.multidex:multidex:2.0.1")

    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit)
}
