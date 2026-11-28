package com.example.autodraw

import android.content.Context
import java.util.Locale

/** TR/EN/FR language helper. The app and the service run in the same process, so the state is shared. */
object L {
    const val TR = 0
    const val EN = 1
    const val FR = 2

    @Volatile
    var lang: Int = TR

    val tr: Boolean get() = lang == TR

    fun init(ctx: Context) {
        val sp = ctx.getSharedPreferences("otociz", Context.MODE_PRIVATE)
        lang = if (sp.contains("lang")) {
            when (sp.getString("lang", "tr")) {
                "tr" -> TR
                "fr" -> FR
                else -> EN
            }
        } else {
            when (Locale.getDefault().language) {
                "tr" -> TR
                "fr" -> FR
                else -> EN
            }
        }
    }

    fun set(ctx: Context, language: Int) {
        lang = language
        val code = when (language) {
            TR -> "tr"
            FR -> "fr"
            else -> "en"
        }
        ctx.getSharedPreferences("otociz", Context.MODE_PRIVATE)
            .edit().putString("lang", code).apply()
    }

    /** If no French text is given, English is shown. */
    fun t(trText: String, enText: String, frText: String? = null): String = when (lang) {
        TR -> trText
        FR -> frText ?: enText
        else -> enText
    }
}
