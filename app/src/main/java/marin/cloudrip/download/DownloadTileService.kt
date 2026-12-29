package marin.cloudrip.download

import marin.cloudrip.ui.g

import android.annotation.SuppressLint
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import marin.cloudrip.R
import marin.cloudrip.core.TaskStatus

/**
 * 状态栏快捷设置磁贴：一键「暂停全部 / 继续全部」下载。
 *
 * - 有任务在排队或运行 → 点按调用 [DownloadEngine.pauseAll]
 * - 否则 → 把所有已暂停的任务逐个恢复
 * - 磁贴状态实时反映是否有活跃下载（onStartListening 时刷新，点按后再刷新一次）
 */
@SuppressLint("NewApi")
class DownloadTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refresh()
    }

    override fun onTileAdded() {
        super.onTileAdded()
        refresh()
    }

    override fun onClick() {
        super.onClick()
        val list = DownloadEngine.tasks.value
        val active = list.any { it.status == TaskStatus.RUNNING || it.status == TaskStatus.QUEUED }
        if (active) {
            DownloadEngine.pauseAll()
        } else {
            list.filter { it.status == TaskStatus.PAUSED }.forEach { DownloadEngine.resume(it.id) }
        }
        refresh()
    }

    private fun refresh() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val tile: Tile = qsTile ?: return
        val list = DownloadEngine.tasks.value
        val active = list.any { it.status == TaskStatus.RUNNING || it.status == TaskStatus.QUEUED }
        val paused = list.count { it.status == TaskStatus.PAUSED }
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = g("CloudRip 下载", "CloudRip Downloads")
        tile.icon = Icon.createWithResource(this, R.drawable.ic_logo_cloudrip)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (active) g("点按暂停全部", "Tap to pause all") else if (paused > 0) g("点按继续 $paused 项", "Tap to resume $paused") else g("暂无下载任务", "No download tasks")
        }
        tile.updateTile()
    }
}