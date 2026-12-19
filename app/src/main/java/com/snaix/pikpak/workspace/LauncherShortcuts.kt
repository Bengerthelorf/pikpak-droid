package com.snaix.pikpak.workspace

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import com.snaix.pikpak.MainActivity
import com.snaix.pikpak.R
import com.snaix.pikpak.account.AccountSession
import com.snaix.pikpak.drive.FolderRoute
import com.snaix.pikpak.drive.preview.digestKey

internal object LauncherShortcuts {
    const val DRIVE = "drive"
    const val RESUME = "continue-watching"
    const val DOWNLOAD = "cloud-download"
    private const val PIN = "folder-"
    private const val ACTION = "com.snaix.pikpak.OPEN_SHORTCUT"
    private const val ID = "shortcut"
    private const val ACCOUNT = "account"
    private const val FOLDER = "folder"
    private val generic = setOf(DRIVE, RESUME, DOWNLOAD)

    fun read(intent: Intent): String? {
        if (intent.action != ACTION) return null
        val id = intent.getStringExtra(ID) ?: return null
        return id.takeIf { it in generic || it.startsWith(PIN) && it.length <= 64 }
    }

    @Synchronized
    fun publish(context: Context) {
        try {
            val manager = context.getSystemService(ShortcutManager::class.java) ?: return
            val available = (manager.maxShortcutCountPerActivity - manager.manifestShortcuts.size).coerceAtLeast(0)
            val shortcuts = listOf(
                DRIVE to R.string.ui_cloud_drive,
                RESUME to R.string.launcher_resume,
                DOWNLOAD to R.string.ui_new_cloud_download,
            ).take(available)
            val existing = manager.dynamicShortcuts.associateBy { it.id }
            val changed = shortcuts.mapNotNull { (id, label) ->
                val old = existing[id]
                val intent = old?.intent
                if (old?.isEnabled == true && old.shortLabel?.toString() == context.getString(label) &&
                    intent != null && read(intent) == id && intent.component == request(context, id).component) null
                else info(context, id, label).build()
            }
            if (changed.isNotEmpty()) manager.addDynamicShortcuts(changed)
        } catch (_: RuntimeException) {
            // OEM launchers can reject queries as well as writes while the user is locked.
        }
    }

    fun canPin(context: Context): Boolean =
        context.getSystemService(ShortcutManager::class.java)?.isRequestPinShortcutSupported == true

    fun pin(context: Context, account: AccountSession, folder: FolderRoute): Boolean {
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return false
        if (!manager.isRequestPinShortcutSupported || folder.id.isBlank()) return false
        val owner = account.account.id
        val id = PIN + digestKey(owner, folder.id)
        val launch = request(context, id).putExtra(ACCOUNT, owner).putExtra(FOLDER, folder.id)
        return runCatching {
            manager.requestPinShortcut(info(context, id, R.string.launcher_folder).setIntent(launch).build(), null)
        }.getOrDefault(false)
    }

    fun verifiedFolder(context: Context, id: String, account: AccountSession): String? {
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return null
        val shortcut = manager.pinnedShortcuts.firstOrNull { it.id == id && it.isEnabled } ?: return null
        val launch = shortcut.intent ?: return null
        val owner = account.account.id
        if (launch.getStringExtra(ACCOUNT) != owner || read(launch) != id) return null
        val folder = launch.getStringExtra(FOLDER)?.takeUnless(String::isBlank) ?: return null
        return folder.takeIf { PIN + digestKey(owner, folder) == id }
    }

    private fun request(context: Context, id: String) =
        Intent(context, MainActivity::class.java).setAction(ACTION).putExtra(ID, id)

    private fun info(context: Context, id: String, label: Int): ShortcutInfo.Builder =
        ShortcutInfo.Builder(context, id)
            .setShortLabel(context.getString(label))
            .setIcon(Icon.createWithResource(context, R.mipmap.ic_launcher))
            .setIntent(request(context, id))
}
