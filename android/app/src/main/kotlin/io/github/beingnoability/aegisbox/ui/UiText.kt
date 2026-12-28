package io.github.beingnoability.aegisbox.ui

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.res.stringResource

/**
 * Locale-aware UI text token allowing controllers and state holders to emit localized
 * messages without holding an Android [Context] or hardcoding English strings.
 */
@Immutable
sealed interface UiText {
    data class Res(
        @StringRes val resId: Int,
        val args: List<Any> = emptyList(),
    ) : UiText {
        constructor(@StringRes resId: Int, vararg args: Any) : this(resId, args.toList())
    }

    data class Dynamic(val value: String) : UiText

    fun resolve(context: Context): String = when (this) {
        is Res -> {
            if (args.isEmpty()) {
                context.getString(resId)
            } else {
                val resolved = args.map { arg -> if (arg is UiText) arg.resolve(context) else arg }.toTypedArray()
                context.getString(resId, *resolved)
            }
        }
        is Dynamic -> value
    }

    fun isNotBlank(): Boolean = when (this) {
        is Res -> true
        is Dynamic -> value.isNotBlank()
    }
}

@Composable
fun UiText.asString(): String = when (this) {
    is UiText.Res -> {
        if (args.isEmpty()) {
            stringResource(resId)
        } else {
            val resolved = args.map { arg -> if (arg is UiText) arg.asString() else arg }.toTypedArray()
            stringResource(resId, *resolved)
        }
    }
    is UiText.Dynamic -> value
}
