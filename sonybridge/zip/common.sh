# Shared by the install and uninstall update-binary scripts (make-zips.sh pastes it in; recovery runs them with
# update-binary <api> <outfd> <zip>). Mounts the system partition the way the ROM's own installer does
# (install/bin/backuptool.sh): system-as-root, ext4 on by-name/system, mounted at /mnt/system, the system folder
# inside it at $S.
OUTFD=/proc/self/fd/$2
ZIP=$3
ui() { echo "ui_print $*" >> $OUTFD; echo "ui_print" >> $OUTFD; }
die() { ui "ERROR: $*"; ui "Stopped here."; umount $M 2>/dev/null; exit 1; }

B=priv-app/LilacSonyBridge
P=app/ImageProcessorPermission
BK=etc/lilac-backup          # the ROM's own permission package; its presence means "installed by this zip"
A=addon.d/70-lilac-sonybridge.sh
CTX=u:object_r:system_file:s0

DEV=$(getprop ro.product.device)
[ "$DEV" = lilac ] || [ "$(getprop ro.build.product)" = lilac ] || die "this zip is for lilac (Xperia XZ1 Compact), not $DEV"

SYSDEV=$(readlink -nf /dev/block/bootdevice/by-name/system)
M=/mnt/system
grep -q "^$SYSDEV " /proc/mounts && umount $(grep "^$SYSDEV " /proc/mounts | cut -d" " -f2)
mkdir -p $M
mount -t ext4 -o rw,discard $SYSDEV $M || die "could not mount $SYSDEV at $M"
S=$M/system
[ -f $S/build.prop ] || die "no system found on $SYSDEV"

# put <file in the zip's system folder> <path under $S> <mode>: copy with root ownership and the system label.
put() {
  mkdir -p $(dirname $S/$2)
  chmod 755 $(dirname $S/$2); chown 0:0 $(dirname $S/$2); chcon $CTX $(dirname $S/$2)
  cp -f $1 $S/$2 || die "could not write $S/$2"
  chmod $3 $S/$2; chown 0:0 $S/$2; chcon $CTX $S/$2
}
