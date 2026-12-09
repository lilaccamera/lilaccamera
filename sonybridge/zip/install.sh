ui "Lilac Sony Bridge: install"
[ -f $S/lib64/libcacao_client.so ] || die "this ROM has no Sony photo service (cacao); the bridge cannot work here"
T=/tmp/lilac-bridge
rm -rf $T; mkdir -p $T
unzip -o -q "$ZIP" -d $T || die "could not unpack the zip"

# Keep the ROM's own permission package for the uninstall zip, once: a second flash must not save our copy over it.
if [ ! -d $S/$BK ]; then
  mkdir -p $S/$BK; chmod 755 $S/$BK; chcon $CTX $S/$BK
  if [ -f $S/$P/ImageProcessorPermission.apk ]; then
    cp -p $S/$P/ImageProcessorPermission.apk $S/$BK/ || die "could not back up the ROM's permission package"
    ui "Saved the ROM's permission package in /system/$BK"
  fi
fi
put $T/system/$P/ImageProcessorPermission.apk $P/ImageProcessorPermission.apk 644
ui "Installed /system/$P (Lilac's copy)"
rm -rf $S/$B
put $T/system/$B/LilacSonyBridge.apk $B/LilacSonyBridge.apk 644
ui "Installed /system/$B"
put $T/system/$A $A 755
ui "Installed /system/$A (keeps both after ROM updates)"

rm -rf $T; sync; umount $M
ui "Done. Reboot. If a normal (non-system) copy of the bridge is installed, uninstall it first."
