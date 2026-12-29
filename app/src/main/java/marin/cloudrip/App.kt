package marin.cloudrip

import android.app.Application
import marin.cloudrip.core.HistoryStore
import marin.cloudrip.core.SessionStore
import marin.cloudrip.core.XunleiDevice
import marin.cloudrip.core.XunleiSession
import marin.cloudrip.crash.CrashHandler
import marin.cloudrip.download.DownloadEngine
import marin.cloudrip.download.DownloadNotifier
import marin.cloudrip.download.GopeedEngine
import marin.cloudrip.ui.ThemePrefs

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashHandler.install(this)
        DownloadEngine.init(this)
        DownloadNotifier.ensureChannel(this)
        GopeedEngine.syncInstalledState(this)
        SessionStore.init(this)
        XunleiDevice.init(this)
        XunleiSession.init(this)
        marin.cloudrip.core.LangPrefs.init(this)
        HistoryStore.init(this)
        ThemePrefs.init(this)
    }
}