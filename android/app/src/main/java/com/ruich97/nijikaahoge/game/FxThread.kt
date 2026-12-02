package com.ruich97.nijikaahoge.game

import android.os.Handler
import android.os.HandlerThread
import android.os.Process

/**
 * Side thread for audio/haptic system calls.
 *
 * SoundPool.play() and Vibrator.vibrate() look cheap but both end in binder
 * IPC (AudioTrack setup in audioserver, vibrator HAL). On the watch a single
 * SoundPool.play() for a warmed clip measured 14 ms on the GL thread at the
 * moment Ryo is fed, which is a whole dropped frame. The renderer only posts
 * here; latency to the speaker/motor is unchanged within a frame.
 */
internal object FxThread {
    val handler: Handler by lazy {
        val t = HandlerThread("AhogeFx", Process.THREAD_PRIORITY_AUDIO)
        t.start()
        Handler(t.looper)
    }
}
