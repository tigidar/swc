/*
 * strut_statvfs.c — a `statvfs(3)` wrapper for the disk widget.
 *
 * `scala-native` posixlib 0.5.12's own binding
 * (`scala.scalanative.posix.sys.statvfs`) never copies `f_blocks` or
 * `f_bfree`: its generated C shim (`scalanative_statvfs_copy`, posixlib's
 * `statvfs.c`) assigns `f_bsize`, `f_frsize`, then jumps straight to
 * `f_bavail` — every reading comes back with `blocks == 0`, which
 * `DiskUsage.fromStatvfs` (rightly) treats as "no reading" (R1), so the
 * widget always showed `disk --` even with a real local root filesystem
 * (confirmed on this host: `python3 -c "import os;
 * print(os.statvfs('/'))"` returns real values while the posixlib-bound
 * probe did not). Binding `statvfs(3)` directly here — compiled against
 * this platform's own `<sys/statvfs.h>`, so the real struct's size and
 * layout are resolved by this build's C compiler, never guessed in Scala
 * — sidesteps the broken shim without touching the external library,
 * same three-layer FFI convention as
 * `compositor/resources/scala-native/wlr_helpers.c`.
 */

#include <sys/statvfs.h>

/* out[0..3] = blocks, bfree, bavail, frsize (`DiskUsage.fromStatvfs`'s inputs); return value is `statvfs(3)`'s own result. */
int strut_statvfs(const char *path, unsigned long *out) {
    struct statvfs sv;
    int rc = statvfs(path, &sv);
    if (rc != 0) {
        return rc;
    }
    out[0] = (unsigned long) sv.f_blocks;
    out[1] = (unsigned long) sv.f_bfree;
    out[2] = (unsigned long) sv.f_bavail;
    out[3] = (unsigned long) sv.f_frsize;
    return 0;
}
