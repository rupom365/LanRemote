# lanphone registers these methods and looks up its callbacks by name.
-keep class dev.rupom.lanremote.host.PhoneLink { *; }
# Started by name from adb shell.
-keep class dev.rupom.lanremote.host.Pilot { public static void main(java.lang.String[]); }
