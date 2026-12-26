# Android API 1 cores export this Java symbol by name.
-keep class com.snaix.pikpak.NativeClient {
    public native java.lang.String request(java.lang.String);
}

-keep class com.snaix.pikpak.library.metatube.NativeMetaTube { native <methods>; }
