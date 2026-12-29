package marin.cloudrip.core

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * 应用界面语言（批46 多语言第一批）：
 * mode = "system"（跟随系统，默认） / "zh"（简体中文） / "en"（English）。
 * 目前仅应用外壳与设置页接入 `ui.tr("中文", "English")`，其余页面后续批次逐步抽取。
 */
object LangPrefs {

    private const val PREFS = "cloudrip_lang"
    private const val KEY = "mode"
    const val SYSTEM = "system"
    const val ZH = "zh"
    const val EN = "en"

    private val _mode = MutableStateFlow(SYSTEM)
    val mode: StateFlow<String> = _mode.asStateFlow()

    /** 供非组合代码（辅助函数 / Toast / 数据整理）快速判断当前是否为中文 */
    @Volatile
    var currentIsZh: Boolean = true
        private set

    private fun refreshFlag(context: Context, mode: String) {
        currentIsZh = isChinese(context, mode)
    }

    fun init(context: Context) {
        val sp = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val m = sp.getString(KEY, SYSTEM) ?: SYSTEM
        _mode.value = m
        refreshFlag(context, m)
    }

    fun setMode(context: Context, mode: String) {
        val v = when (mode) {
            ZH, EN -> mode
            else -> SYSTEM
        }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, v).apply()
        _mode.value = v
        refreshFlag(context, v)
    }

    /** 该模式下是否显示简体中文 */
    fun isChinese(context: Context, mode: String): Boolean = when (mode) {
        ZH -> true
        EN -> false
        else -> Locale.getDefault().language.startsWith("zh")
    }
}
