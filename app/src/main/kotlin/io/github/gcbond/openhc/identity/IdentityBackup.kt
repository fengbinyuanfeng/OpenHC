package io.github.gcbond.openhc.identity

import android.content.Context
import android.os.Environment
import io.github.gcbond.openhc.IdentityLoader
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.core.common.identity.IdentityAssets
import java.io.File
import java.io.IOException

/**
 * 配对身份的备份与恢复。
 *
 * 身份参数原本只存在安装包里（`assets/openhc-identity.json`）。换车机、重装、或者哪天误删了文件，
 * 车主就得重新跟手机配一次；这里给一条「导出到存储卡 → 以后导回来」的路：
 *
 * - 导出：把当前生效的身份写成规范格式，落到 `/sdcard/OpenHC/openhc-identity-backup.json`；
 * - 导入：从同一个文件读回来，先用 [IdentityJson.parseText] 校验，校验通过才写进应用私有目录的覆盖文件，
 *   之后 [IdentityLoader] 优先用它。
 *
 * **备份文件里有配对密钥**，谁拿到它就能冒充这台车机，所以界面上要写清楚别外传。
 * 导入的文件只写进私有目录（别的应用和文件管理器进不去），不碰安装包里的那份。
 */
object IdentityBackup {

    /** 备份文件名（固定，方便车主找、也方便下次导入）。 */
    const val FILE_NAME = "openhc-identity-backup.json"

    /** 备份放的目录，和「导出日志」是同一个。 */
    private const val LEGACY_DIR = "OpenHC"

    /** 导入后写进私有目录的覆盖文件；[IdentityLoader] 优先读它。 */
    fun overrideFile(context: Context): File = File(context.filesDir, IdentityAssets.ASSET_FILE_NAME)

    /** 导出当前生效的身份到外置存储；返回给车主看的一句话（含完整路径）。 */
    @Suppress("DEPRECATION")
    fun export(context: Context): String {
        val assets = when (val result = IdentityLoader.load(context)) {
            is IdentityLoader.Result.Loaded -> result.assets
            is IdentityLoader.Result.Missing -> return context.getString(R.string.identity_backup_none)
            is IdentityLoader.Result.Invalid -> return context.getString(R.string.identity_backup_invalid, result.reason)
        }
        return try {
            val root = Environment.getExternalStorageDirectory()
                ?: return context.getString(R.string.identity_backup_failed, "读不到外置存储")
            val dir = File(root, LEGACY_DIR)
            if (!dir.exists() && !dir.mkdirs()) {
                return context.getString(R.string.identity_backup_failed, "建不了目录 ${dir.absolutePath}")
            }
            val target = File(dir, FILE_NAME)
            target.writeText(IdentityJson.encode(assets), Charsets.UTF_8)
            context.getString(R.string.identity_backup_exported, target.absolutePath)
        } catch (e: IOException) {
            context.getString(R.string.identity_backup_failed, e.message ?: e.javaClass.simpleName)
        } catch (e: SecurityException) {
            context.getString(R.string.identity_backup_failed, e.message ?: e.javaClass.simpleName)
        }
    }

    /** 从外置存储导回身份；校验通过才写覆盖文件，下次连接生效。返回给车主看的一句话。 */
    @Suppress("DEPRECATION")
    fun import(context: Context): String {
        return try {
            val root = Environment.getExternalStorageDirectory()
                ?: return context.getString(R.string.identity_backup_failed, "读不到外置存储")
            val source = File(File(root, LEGACY_DIR), FILE_NAME)
            if (!source.exists()) return context.getString(R.string.identity_backup_missing, source.absolutePath)
            val text = source.inputStream().use { IdentityJson.decodeUtf8(IdentityJson.readLimited(it)) }
            val assets = try {
                IdentityJson.parseText(text)
            } catch (e: IllegalArgumentException) {
                // 只取 message：解析器的内部异常里可能带一段原文（里面有密钥）。
                return context.getString(R.string.identity_backup_invalid, e.message ?: "格式不对")
            }
            val target = overrideFile(context)
            // 先写临时文件再改名：中途失败不会留下半截的身份文件。
            val temp = File(target.parentFile, target.name + ".tmp")
            temp.writeText(IdentityJson.encode(assets), Charsets.UTF_8)
            if (!temp.renameTo(target)) {
                temp.delete()
                return context.getString(R.string.identity_backup_failed, "写不进 ${target.absolutePath}")
            }
            context.getString(R.string.identity_backup_imported)
        } catch (e: IOException) {
            context.getString(R.string.identity_backup_failed, e.message ?: e.javaClass.simpleName)
        } catch (e: SecurityException) {
            context.getString(R.string.identity_backup_failed, e.message ?: e.javaClass.simpleName)
        }
    }
}
