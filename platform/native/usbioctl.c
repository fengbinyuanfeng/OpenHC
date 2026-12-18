/*
 * libopenhc_usbioctl.so — 安卓 4.x 的 usbfs ioctl 垫片。
 *
 * 为什么需要：安卓 4.x 没有 UsbDeviceConnection.setInterface（API 21 才有）。
 * 用标准请求 SET_INTERFACE 走 controlTransfer，手机那边会照做，但内核 usbfs 的
 * 端点表（dev->ep_in/ep_out）不会更新——它只由 usb_set_interface()（USBDEVFS_SETINTERFACE
 * ioctl 的内核实现）维护。表不更新，之后每次 bulkTransfer 都立刻返回 -1（-ENOENT）。
 * 所以必须从用户态直接发 USBDEVFS_SETINTERFACE ioctl。
 *
 * 不依赖 libc：全部用裸系统调用（bionic 当年也是这么实现的），-nostdlib 链接，
 * 装到安卓 4.1～7.x 的任何 ABI 上都能加载。
 *
 * JNI 目标类：io.github.gcbond.openhc.platform.usb.UsbIoctl
 *
 * 重新编译（需要 zig，pip install ziglang 即可；不需要 NDK）：
 *   zig cc -target arm-linux-android     -fPIC -O2 -shared -nostdlib -o ../src/main/jniLibs/armeabi-v7a/libopenhc_usbioctl.so usbioctl.c
 *   zig cc -target i386-linux-android    -fPIC -O2 -shared -nostdlib -o ../src/main/jniLibs/x86/libopenhc_usbioctl.so usbioctl.c
 *   zig cc -target aarch64-linux-android -fPIC -O2 -shared -nostdlib -o ../src/main/jniLibs/arm64-v8a/libopenhc_usbioctl.so usbioctl.c
 *   zig cc -target x86_64-linux-android  -fPIC -O2 -shared -nostdlib -o ../src/main/jniLibs/x86_64/libopenhc_usbioctl.so usbioctl.c
 */

typedef unsigned char u8;
typedef int s32;
typedef unsigned int u32;
typedef unsigned long ulong;

/* ---- 裸 ioctl 系统调用 ---- */
#if defined(__arm__)
static inline long raw_ioctl(long fd, ulong request, ulong arg) {
    register long r0 __asm__("r0") = fd;
    register long r1 __asm__("r1") = request;
    register long r2 __asm__("r2") = arg;
    register long r7 __asm__("r7") = 54; /* __NR_ioctl (EABI) */
    __asm__ volatile("svc 0" : "+r"(r0) : "r"(r1), "r"(r2), "r"(r7) : "memory");
    return r0;
}
#elif defined(__i386__)
static inline long raw_ioctl(long fd, ulong request, ulong arg) {
    long ret;
    __asm__ volatile("int $0x80"
                     : "=a"(ret)
                     : "0"(54L), "b"(fd), "c"(request), "d"(arg)
                     : "memory");
    return ret;
}
#elif defined(__x86_64__)
static inline long raw_ioctl(long fd, ulong request, ulong arg) {
    long ret;
    register long r10 __asm__("r10") = 0;
    __asm__ volatile("syscall"
                     : "=a"(ret)
                     : "0"(16L), "D"(fd), "S"(request), "d"(arg), "r"(r10)
                     : "rcx", "r11", "memory");
    return ret;
}
#elif defined(__aarch64__)
static inline long raw_ioctl(long fd, ulong request, ulong arg) {
    register long x0 __asm__("x0") = fd;
    register long x1 __asm__("x1") = request;
    register long x2 __asm__("x2") = arg;
    register long x8 __asm__("x8") = 29; /* __NR_ioctl */
    __asm__ volatile("svc 0" : "+r"(x0) : "r"(x1), "r"(x2), "r"(x8) : "memory");
    return x0;
}
#else
#error "unsupported architecture"
#endif

/* asm-generic 的 _IOR('U', nr, size) */
#define USBDEVFS_SETINTERFACE 0x80085504UL  /* _IOR('U', 4,  struct usbdevfs_setinterface{uint,uint}) */
#define USBDEVFS_CLEAR_HALT 0x80045515UL    /* _IOR('U', 21, unsigned int) */
#define USBDEVFS_GET_INTERFACE 0x8004550cUL /* _IOR('U', 12, unsigned int) */

#define EXPORT __attribute__((visibility("default"), used))
/* JNICALL 在安卓上为空；参数里多出来的 JNIEnv* 和 jclass 由调用约定忽略 */
#define JNICALL_ANDROID

typedef struct {
    u32 interface;
    u32 altsetting;
} setinterface_t;

/* 返回值：0 成功；负数为 -errno（与内核 ioctl 一致） */
EXPORT s32 JNICALL_ANDROID
Java_io_github_gcbond_openhc_platform_usb_UsbIoctl_nativeSetInterface(
    void *env, void *thiz, s32 fd, s32 ifNumber, s32 alternateSetting) {
    (void)env;
    (void)thiz;
    setinterface_t setintf;
    setintf.interface = (u32)ifNumber;
    setintf.altsetting = (u32)alternateSetting;
    long r = raw_ioctl((long)fd, USBDEVFS_SETINTERFACE, (ulong)&setintf);
    return r < 0 ? (s32)r : 0;
}

EXPORT s32 JNICALL_ANDROID
Java_io_github_gcbond_openhc_platform_usb_UsbIoctl_nativeClearHalt(
    void *env, void *thiz, s32 fd, s32 endpointAddress) {
    (void)env;
    (void)thiz;
    u32 ep = (u32)endpointAddress;
    long r = raw_ioctl((long)fd, USBDEVFS_CLEAR_HALT, (ulong)&ep);
    return r < 0 ? (s32)r : 0;
}

/* 返回内核记录的备用设置号（>=0），或负的 -errno */
EXPORT s32 JNICALL_ANDROID
Java_io_github_gcbond_openhc_platform_usb_UsbIoctl_nativeGetInterface(
    void *env, void *thiz, s32 fd, s32 ifNumber) {
    (void)env;
    (void)thiz;
    u32 ifno = (u32)ifNumber;
    long r = raw_ioctl((long)fd, USBDEVFS_GET_INTERFACE, (ulong)&ifno);
    return (s32)r;
}
