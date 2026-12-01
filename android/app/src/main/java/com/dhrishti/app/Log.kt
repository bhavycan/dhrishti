package com.dhrishti.app

/** All app logging uses one tag: `adb logcat -s Dhrishti`. */
object Log {
    const val TAG = "Dhrishti"

    fun d(msg: String) = android.util.Log.d(TAG, msg)
    fun i(msg: String) = android.util.Log.i(TAG, msg)
    fun w(msg: String) = android.util.Log.w(TAG, msg)
    fun e(msg: String, t: Throwable? = null) = android.util.Log.e(TAG, msg, t)
}
