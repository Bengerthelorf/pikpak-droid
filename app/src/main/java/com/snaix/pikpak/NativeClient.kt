package com.snaix.pikpak

// The Android Core exports this exact JNI class name.
internal object NativeClient {
    external fun request(json: String): String
}
