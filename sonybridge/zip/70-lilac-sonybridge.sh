#!/sbin/sh
#
# ADDOND_VERSION=2
#
# /system/addon.d/70-lilac-sonybridge.sh, from the Lilac Sony Bridge recovery zip.
# During a ROM update, keeps /system/priv-app/LilacSonyBridge and Lilac's copy of
# /system/app/ImageProcessorPermission; the ROM's new copy of the latter becomes the one the uninstall zip restores.
#

. /tmp/backuptool.functions

B=priv-app/LilacSonyBridge/LilacSonyBridge.apk
P=app/ImageProcessorPermission/ImageProcessorPermission.apk
BK=etc/lilac-backup

case "$1" in
  backup)
    backup_file $S/$B
    backup_file $S/$P
  ;;
  restore)
    rm -rf $S/$BK; mkdir -p $S/$BK; chcon u:object_r:system_file:s0 $S/$BK
    [ -f $S/$P ] && cp -p $S/$P $S/$BK/
    restore_file $S/$B
    restore_file $S/$P
    chcon u:object_r:system_file:s0 $(dirname $S/$B) $(dirname $S/$P)
  ;;
esac
