-keep class com.example.aspectedge.HookEntry {
    public <init>();
    public void handleLoadPackage(de.robv.android.xposed.callbacks.XC_LoadPackage$LoadPackageParam);
}
-keep class com.example.aspectedge.MainActivity { *; }
-keep class com.example.aspectedge.ScriptBridgeProvider { *; }
-keep class com.example.aspectedge.ScriptWakeReceiver { *; }
-keep class com.example.aspectedge.BootReceiver { *; }
-dontwarn de.robv.android.xposed.**
