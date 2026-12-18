package com.sensorforward.gesture.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.automirrored.rounded.VolumeDown
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.FlashlightOn
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Screenshot
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.ui.graphics.vector.ImageVector
import com.sensorforward.gesture.actions.PhoneAction

fun PhoneAction.icon(): ImageVector = when (this) {
    PhoneAction.NONE -> Icons.Rounded.Block
    PhoneAction.MEDIA_PLAY_PAUSE -> Icons.Rounded.PlayArrow
    PhoneAction.MEDIA_NEXT -> Icons.Rounded.SkipNext
    PhoneAction.MEDIA_PREV -> Icons.Rounded.SkipPrevious
    PhoneAction.VOLUME_UP -> Icons.AutoMirrored.Rounded.VolumeUp
    PhoneAction.VOLUME_DOWN -> Icons.AutoMirrored.Rounded.VolumeDown
    PhoneAction.MUTE_TOGGLE -> Icons.AutoMirrored.Rounded.VolumeOff
    PhoneAction.BACK -> Icons.AutoMirrored.Rounded.ArrowBack
    PhoneAction.HOME -> Icons.Rounded.Home
    PhoneAction.RECENTS -> Icons.AutoMirrored.Rounded.List
    PhoneAction.NOTIFICATIONS -> Icons.Rounded.Notifications
    PhoneAction.LOCK_SCREEN -> Icons.Rounded.Lock
    PhoneAction.SCROLL_UP -> Icons.Rounded.KeyboardArrowUp
    PhoneAction.SCROLL_DOWN -> Icons.Rounded.KeyboardArrowDown
    PhoneAction.CLICK_CENTER -> Icons.Rounded.TouchApp
    PhoneAction.FLASHLIGHT -> Icons.Rounded.FlashlightOn
    PhoneAction.SCREENSHOT -> Icons.Rounded.Screenshot
}
