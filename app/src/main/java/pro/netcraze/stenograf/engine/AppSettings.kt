package pro.netcraze.stenograf.engine

import android.content.Context
import android.content.SharedPreferences

/** Отдельные технические настройки движка; пользовательские настройки лежат в AppPrefs. */
object AppSettings {
    fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences("stenograf_engine", Context.MODE_PRIVATE)
}
