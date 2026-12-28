package marin.cloudrip

import android.app.Application
import marin.cloudrip.core.SessionStore
import marin.cloudrip.download.DownloadEngine
import marin.cloudrip.download.DownloadNotifier

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        DownloadEngine.init(this)
        DownloadNotifier.ensureChannel(this)
        SessionStore.init(this)
    }
}