ui "Lilac Sony Bridge: uninstall"
if [ -d $S/$BK ]; then
  rm -rf $S/$P
  if [ -f $S/$BK/ImageProcessorPermission.apk ]; then
    put $S/$BK/ImageProcessorPermission.apk $P/ImageProcessorPermission.apk 644
    ui "Restored the ROM's /system/$P"
  else
    ui "Removed Lilac's /system/$P (the ROM had none)"
  fi
  rm -rf $S/$BK
else
  ui "/system/$P left alone: not installed by the Lilac zip"
fi
rm -rf $S/$B $S/$A
ui "Removed /system/$B and /system/$A"
sync; umount $M
ui "Done. Reboot."
