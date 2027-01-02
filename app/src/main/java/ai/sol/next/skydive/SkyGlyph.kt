// Copyright 2027 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import ai.sol.next.R
import android.content.Context
import android.graphics.drawable.Drawable
import androidx.annotation.DrawableRes
import kotlin.math.roundToInt

/** Lucide 1.98.0 vectors shared by the overlay host and Compose. See assets/licenses/Lucide.txt. */
internal enum class SkyGlyph(@DrawableRes val resId: Int) {
    MIC(R.drawable.sky_lucide_mic),
    MIC_OFF(R.drawable.sky_lucide_mic_off),
    SQUARE(R.drawable.sky_lucide_square),
    PAUSE(R.drawable.sky_lucide_pause),
    PLAY(R.drawable.sky_lucide_play),
    KEYBOARD(R.drawable.sky_lucide_keyboard),
    SEND(R.drawable.sky_lucide_send),
    CHEVRON_DOWN(R.drawable.sky_lucide_chevron_down),
    CHEVRON_UP(R.drawable.sky_lucide_chevron_up),
    CIRCLE_X(R.drawable.sky_lucide_circle_x),
    X(R.drawable.sky_lucide_x),
    PLUS(R.drawable.sky_lucide_plus),
    GRIP(R.drawable.sky_lucide_grip),
    ELLIPSIS(R.drawable.sky_lucide_ellipsis),
    AUDIO_LINES(R.drawable.sky_lucide_audio_lines),
    PHONE_OFF(R.drawable.sky_lucide_phone_off),
    SMARTPHONE(R.drawable.sky_lucide_smartphone),
    CORNER_DOWN_LEFT(R.drawable.sky_lucide_corner_down_left),
    ERASER(R.drawable.sky_lucide_eraser),
    MINUS(R.drawable.sky_lucide_minus),
    MESSAGE_SQUARE(R.drawable.sky_lucide_message_square),
    ARROW_UP(R.drawable.sky_lucide_arrow_up),
    MONITOR(R.drawable.sky_lucide_monitor),
    SCAN_EYE(R.drawable.sky_lucide_scan_eye),
    SCREEN_SHARE(R.drawable.sky_lucide_screen_share),
    MOUSE_POINTER_2(R.drawable.sky_lucide_mouse_pointer_2),
    APP_WINDOW(R.drawable.sky_lucide_app_window),
    VOLUME_2(R.drawable.sky_lucide_volume_2),
    VOLUME_X(R.drawable.sky_lucide_volume_x),
    CHECK(R.drawable.sky_lucide_check);

    /** Every control owns its tint and bounds, even across multiple displays. */
    fun drawable(context: Context, color: Int, sizeDp: Int = 20): Drawable {
        val size = (sizeDp * context.resources.displayMetrics.density).roundToInt().coerceAtLeast(1)
        return requireNotNull(context.getDrawable(resId)).mutate().apply {
            setTint(color)
            setBounds(0, 0, size, size)
        }
    }
}
