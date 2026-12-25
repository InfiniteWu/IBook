package io.github.johnwoo.starread.data.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** 阅读页纸质底色:跟主题 / 米黄 / 豆绿(护眼)。 */
enum class PaperTint { FOLLOW, SEPIA, GREEN }

data class AppSettings(
    val fontSizeSp: Int = 18,
    val lineHeight: Float = 1.4f,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    /** 屏幕亮度系数,-1f = 跟随系统(默认);0.3~1f = 阅读页自定义亮度。 */
    val brightness: Float = -1f,
    val paperTint: PaperTint = PaperTint.FOLLOW,
    /** 智能排版:去空行/接断行/段首缩进(TXT 加载时生效)。 */
    val smartFormat: Boolean = true,
    /** 休息提醒:连续阅读多少分钟弹提醒,0 = 关闭。 */
    val restMinutes: Int = 30,
)

@Singleton
class SettingsRepository @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: Context,
) {
    private object Keys {
        val FONT_SIZE = intPreferencesKey("font_size_sp")
        val LINE_HEIGHT = floatPreferencesKey("line_height")
        val THEME_MODE = intPreferencesKey("theme_mode")
        val BRIGHTNESS = floatPreferencesKey("brightness")
        val PAPER_TINT = intPreferencesKey("paper_tint")
        val SMART_FORMAT = booleanPreferencesKey("smart_format")
        val REST_MINUTES = intPreferencesKey("rest_minutes")
        val LIBRARY_DIR = stringPreferencesKey("library_dir_uri")
    }

    val settings: Flow<AppSettings> = context.settingsDataStore.data.map { p ->
        AppSettings(
            fontSizeSp = p[Keys.FONT_SIZE] ?: 18,
            lineHeight = p[Keys.LINE_HEIGHT] ?: 1.4f,
            themeMode = p[Keys.THEME_MODE]?.let { ix -> ThemeMode.entries.getOrNull(ix) } ?: ThemeMode.SYSTEM,
            brightness = p[Keys.BRIGHTNESS] ?: -1f,
            paperTint = p[Keys.PAPER_TINT]?.let { ix -> PaperTint.entries.getOrNull(ix) } ?: PaperTint.FOLLOW,
            smartFormat = p[Keys.SMART_FORMAT] ?: true,
            restMinutes = p[Keys.REST_MINUTES] ?: 30,
        )
    }

    suspend fun setFontSize(sp: Int) {
        context.settingsDataStore.edit { it[Keys.FONT_SIZE] = sp }
    }

    suspend fun setLineHeight(multiplier: Float) {
        context.settingsDataStore.edit { it[Keys.LINE_HEIGHT] = multiplier }
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.settingsDataStore.edit { it[Keys.THEME_MODE] = mode.ordinal }
    }

    suspend fun setBrightness(value: Float) {
        context.settingsDataStore.edit {
            it[Keys.BRIGHTNESS] = if (value < 0) -1f else value.coerceIn(0.3f, 1f)
        }
    }

    suspend fun setPaperTint(tint: PaperTint) {
        context.settingsDataStore.edit { it[Keys.PAPER_TINT] = tint.ordinal }
    }

    suspend fun setSmartFormat(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.SMART_FORMAT] = enabled }
    }

    suspend fun setRestMinutes(minutes: Int) {
        context.settingsDataStore.edit { it[Keys.REST_MINUTES] = minutes.coerceIn(0, 120) }
    }

    /** 书库目录(tree URI 字符串);null = 未设置。 */
    val libraryDir: Flow<String?> = context.settingsDataStore.data.map { it[Keys.LIBRARY_DIR] }

    suspend fun setLibraryDir(uri: String?) {
        context.settingsDataStore.edit { p ->
            if (uri == null) p.remove(Keys.LIBRARY_DIR) else p[Keys.LIBRARY_DIR] = uri
        }
    }
}