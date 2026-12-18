package com.sensorforward.gesture.actions

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.Build
import android.view.KeyEvent
import kotlin.math.roundToInt

object PhoneActions {
    @Volatile private var flashlightOn = false

    /** Execute a mapped action. Returns true if the action was dispatched successfully. */
    fun execute(context: Context, action: PhoneAction): Boolean {
        if (action == PhoneAction.NONE) return true
        if (action.requiresApi > 0 && Build.VERSION.SDK_INT < action.requiresApi) return false
        if (action.requiresAccessibility) {
            val svc = GestureAccessibilityService.instance ?: return false
            return try { svc.execute(action) } catch (_: Exception) { false }
        }
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        return when (action) {
            PhoneAction.MEDIA_PLAY_PAUSE -> sendMediaKey(audio, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            PhoneAction.MEDIA_NEXT -> sendMediaKey(audio, KeyEvent.KEYCODE_MEDIA_NEXT)
            PhoneAction.MEDIA_PREV -> sendMediaKey(audio, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            PhoneAction.VOLUME_UP -> adjustVolume(audio, AudioManager.ADJUST_RAISE)
            PhoneAction.VOLUME_DOWN -> adjustVolume(audio, AudioManager.ADJUST_LOWER)
            PhoneAction.MUTE_TOGGLE -> toggleMute(audio)
            PhoneAction.FLASHLIGHT -> toggleFlashlight(context)
            else -> false
        }
    }

    private fun sendMediaKey(audio: AudioManager?, keyCode: Int): Boolean {
        if (audio == null) return false
        return try {
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            true
        } catch (_: Exception) { false }
    }

    private fun adjustVolume(audio: AudioManager?, direction: Int): Boolean {
        if (audio == null) return false
        return try {
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
            true
        } catch (_: Exception) { false }
    }

    private fun toggleMute(audio: AudioManager?): Boolean {
        if (audio == null) return false
        return try {
            val mute = audio.isStreamMute(AudioManager.STREAM_MUSIC)
            audio.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                if (mute) AudioManager.ADJUST_UNMUTE else AudioManager.ADJUST_MUTE,
                AudioManager.FLAG_SHOW_UI,
            )
            true
        } catch (_: Exception) { false }
    }

    private fun toggleFlashlight(context: Context): Boolean {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return false
        return try {
            val id = cm.cameraIdList.firstOrNull { camId ->
                val chars = cm.getCameraCharacteristics(camId)
                chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: cm.cameraIdList.firstOrNull() ?: return false
            val next = !flashlightOn
            cm.setTorchMode(id, next)
            flashlightOn = next
            true
        } catch (_: Exception) { false }
    }
}
