package com.xayah.core.service.util

import android.content.Context
import android.os.Build
import com.xayah.core.common.util.BuildConfigUtil
import com.xayah.core.data.repository.CloudRepository
import com.xayah.core.data.repository.LabelsRepo
import com.xayah.core.data.repository.MediaRepository
import com.xayah.core.data.repository.PackageRepository
import com.xayah.core.datastore.readCompressionTest
import com.xayah.core.model.BlacklistAppItem
import com.xayah.core.model.BlacklistFileItem
import com.xayah.core.model.CompressionType
import com.xayah.core.model.Configurations
import com.xayah.core.model.ConfigurationsBlacklist
import com.xayah.core.model.FileItem
import com.xayah.core.model.OpType
import com.xayah.core.rootservice.service.RemoteRootService
import com.xayah.core.util.ConfigsConfigurationsName
import com.xayah.core.util.ConfigsSystemAccountsName
import com.xayah.core.util.LogUtil
import com.xayah.core.util.PathUtil
import com.xayah.core.util.SymbolUtil
import com.xayah.core.util.command.BaseUtil
import com.xayah.core.util.command.SELinux
import com.xayah.core.util.command.Tar
import com.xayah.core.util.model.ShellResult
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import javax.inject.Inject

class CommonBackupUtil @Inject constructor(
    @ApplicationContext val context: Context,
    private val appRepo: PackageRepository,
    private val fileRepo: MediaRepository,
    private val cloudRepo: CloudRepository,
    private val labelsRepo: LabelsRepo,
    private val pathUtil: PathUtil,
    private val rootService: RemoteRootService,
) {
    companion object {
        private const val TAG = "CommonBackupUtil"
    }

    private fun log(onMsg: () -> String): String = run {
        val msg = onMsg()
        LogUtil.log { TAG to msg }
        msg
    }

    fun getItselfDst(dstDir: String) = "${dstDir}/DataBackup.apk"

    suspend fun backupItself(dstDir: String): ShellResult = run {
        log { "Backing up itself..." }

        val packageName = context.packageName
        var isSuccess = true
        val out = mutableListOf<String>()
        val sourceDirList = rootService.getPackageSourceDir(packageName, android.os.Process.myUid() / 100000)
        if (sourceDirList.isNotEmpty()) {
            val apkPath = PathUtil.getParentPath(sourceDirList[0])
            val path = "${apkPath}/base.apk"
            val targetPath = getItselfDst(dstDir = dstDir)

            if (rootService.exists(targetPath) && (rootService.getPackageArchiveInfo(targetPath)
                    ?.let {
                        BuildConfigUtil.VERSION_CODE == if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            it.longVersionCode
                        } else {
                            it.versionCode.toLong()
                        }
                    } == true)
            ) {
                out.add(log { "$targetPath exists, skip." })
            } else {
                isSuccess = rootService.copyTo(path = path, targetPath = targetPath, overwrite = true)
                if (isSuccess.not()) {
                    out.add(log { "Failed to copy $path to $targetPath." })
                } else {
                    rootService.setAllPermissions(targetPath)
                    out.add(log { "Copied from $path to $targetPath." })
                }
            }
        } else {
            isSuccess = false
            out.add(log { "Failed to get apk path of $packageName." })
        }

        ShellResult(code = if (isSuccess) 0 else -1, input = listOf(), out = out)
    }

    suspend fun testArchive(src: String, ct: CompressionType) = run {
        var code: Int
        var input: List<String>
        val out = mutableListOf<String>()

        if (context.readCompressionTest().first()) {
            Tar.test(src = src, extra = ct.decompressPara)
                .also { result ->
                    code = result.code
                    input = result.input
                    if (result.isSuccess.not()) {
                        out.add(log { "$src is broken, trying to delete it." })
                        rootService.deleteRecursively(src)
                    } else {
                        out.add(log { "Everything seems fine." })
                    }
                }
        } else {
            code = 0
            input = listOf()
            out.add(log { "Skip testing." })
        }

        ShellResult(code = code, input = input, out = out)
    }

    fun getConfigsDst(dstDir: String) = "${dstDir}/$ConfigsConfigurationsName"

    suspend fun backupConfigs(dstDir: String): ShellResult = run {
        log { "Backing up configs..." }

        val config = Configurations(
            blacklist = ConfigurationsBlacklist(apps = listOf(), files = listOf()),
            cloud = listOf(),
            file = listOf(),
            labels = listOf(),
            labelAppRefs = listOf(),
            labelFileRefs = listOf(),
        )


        val blockedApps = mutableListOf<BlacklistAppItem>()
        appRepo.queryPackages(opType = OpType.BACKUP, blocked = true).forEach {
            blockedApps.add(BlacklistAppItem(it.packageName, it.userId))
        }
        val blockedFiles = mutableListOf<BlacklistFileItem>()
        fileRepo.query(opType = OpType.BACKUP, blocked = true).forEach {
            blockedFiles.add(BlacklistFileItem(it.name, it.path))
        }
        mutableListOf<BlacklistFileItem>()
        val files = fileRepo.query(opType = OpType.BACKUP, blocked = false)
        config.blacklist.apps = blockedApps
        config.blacklist.files = blockedFiles
        config.cloud = cloudRepo.query()
        config.file = files.map { FileItem(it.name, it.path) }
        config.labels = labelsRepo.getLabels()
        config.labelAppRefs = labelsRepo.getAppRefs()
        config.labelFileRefs = labelsRepo.getFileRefs()
        val dst = getConfigsDst(dstDir)
        var isSuccess: Boolean
        val out = mutableListOf<String>()
        rootService.writeJson(data = config, dst = dst).also { result ->
            isSuccess = result.isSuccess
            out.addAll(result.out)
        }

        ShellResult(code = if (isSuccess) 0 else -1, input = listOf(), out = out)
    }

    fun getSystemAccountsDst(dstDir: String) = "${dstDir}/$ConfigsSystemAccountsName"

    suspend fun backupSystemAccounts(dstDir: String): ShellResult = run {
        log { "Backing up system accounts..." }
        val out = mutableListOf<String>()
        val users = rootService.getUsers().map { it.id }.ifEmpty { listOf(0) }
        val suffixes = listOf("", "-wal", "-shm", "-journal")
        val relPaths = mutableListOf<String>()
        users.forEach { userId ->
            val bases = listOf(
                "system_ce/$userId/accounts_ce.db",
                "system_de/$userId/accounts_de.db",
                "system/users/$userId/accounts.db",
            )
            bases.forEach { base ->
                suffixes.forEach { suffix ->
                    val rel = "$base$suffix"
                    if (rootService.exists("/data/$rel")) {
                        relPaths.add(rel)
                    }
                }
            }
        }

        if (relPaths.isEmpty()) {
            out.add(log { "No system account databases found, skip." })
            return@run ShellResult(code = 0, input = listOf(), out = out)
        }

        val dst = getSystemAccountsDst(dstDir)
        val quotedPaths = relPaths.joinToString(" ") { "${SymbolUtil.QUOTE}$it${SymbolUtil.QUOTE}" }
        val res = BaseUtil.execute(
            "tar",
            "--totals",
            "-cpf",
            "${SymbolUtil.QUOTE}$dst${SymbolUtil.QUOTE}",
            "-C",
            "/data",
            "--",
            quotedPaths,
        )
        out.addAll(res.out)
        var isSuccess = res.isSuccess
        if (isSuccess) {
            testArchive(src = dst, ct = CompressionType.TAR).also { testRes ->
                isSuccess = isSuccess && testRes.isSuccess
                out.addAll(testRes.out)
            }
        }
        ShellResult(code = if (isSuccess) 0 else -1, input = res.input, out = out)
    }

    suspend fun restoreSystemAccounts(srcDir: String): ShellResult = run {
        log { "Restoring system accounts..." }
        val out = mutableListOf<String>()
        val src = getSystemAccountsDst(srcDir)
        if (rootService.exists(src).not()) {
            out.add(log { "No system accounts archive found at $src, skip." })
            return@run ShellResult(code = 0, input = listOf(), out = out)
        }

        val listRes = BaseUtil.execute("tar", "-tf", "${SymbolUtil.QUOTE}$src${SymbolUtil.QUOTE}")
        if (listRes.isSuccess.not()) {
            out.addAll(listRes.out)
            return@run ShellResult(code = -1, input = listRes.input, out = out)
        }

        val archivedFiles = listRes.out.map { it.trim().trimStart('.', '/') }.filter { it.isNotEmpty() && !it.endsWith("/") }
        val parentDirs = archivedFiles.map { PathUtil.getParentPath(it) }.distinct()
        val savedContexts = mutableMapOf<String, String>()
        val savedOwners = mutableMapOf<String, Pair<UInt, UInt>>()

        parentDirs.forEach { relDir ->
            val absDir = "/data/$relDir"
            val ctxRes = SELinux.getContext(path = absDir)
            if (ctxRes.isSuccess && ctxRes.outString.trim().isNotEmpty()) {
                savedContexts[relDir] = ctxRes.outString.trim()
            }
            val (uid, gid) = rootService.getUidGid(absDir)
            savedOwners[relDir] = if (uid != 0u && uid != UInt.MAX_VALUE && gid != UInt.MAX_VALUE) (uid to gid) else (1000u to 1000u)
            // Remove stale SQLite journal/WAL/SHM files before extracting archived databases.
            BaseUtil.execute(
                "rm",
                "-f",
                "${SymbolUtil.QUOTE}$absDir/accounts_ce.db${SymbolUtil.QUOTE}*",
                "${SymbolUtil.QUOTE}$absDir/accounts_de.db${SymbolUtil.QUOTE}*",
                "${SymbolUtil.QUOTE}$absDir/accounts.db${SymbolUtil.QUOTE}*",
            )
        }

        val extractRes = BaseUtil.execute(
            "tar",
            "--totals",
            "-xpf",
            "${SymbolUtil.QUOTE}$src${SymbolUtil.QUOTE}",
            "-C",
            "/data",
        )
        out.addAll(extractRes.out)
        var isSuccess = extractRes.isSuccess

        archivedFiles.forEach { relFile ->
            val absFile = "/data/$relFile"
            val relDir = PathUtil.getParentPath(relFile)
            val (uid, gid) = savedOwners[relDir] ?: (1000u to 1000u)
            val ctx = savedContexts[relDir].orEmpty().ifEmpty { "u:object_r:system_data_file:s0" }
            BaseUtil.execute("chown", "${uid}:${gid}", "${SymbolUtil.QUOTE}$absFile${SymbolUtil.QUOTE}").also {
                isSuccess = isSuccess && it.isSuccess
                out.addAll(it.out)
            }
            BaseUtil.execute("chmod", "0660", "${SymbolUtil.QUOTE}$absFile${SymbolUtil.QUOTE}").also {
                isSuccess = isSuccess && it.isSuccess
                out.addAll(it.out)
            }
            BaseUtil.execute("chcon", "${SymbolUtil.QUOTE}$ctx${SymbolUtil.QUOTE}", "${SymbolUtil.QUOTE}$absFile${SymbolUtil.QUOTE}").also {
                isSuccess = isSuccess && it.isSuccess
                out.addAll(it.out)
            }
        }
        out.add(log { "System accounts restored. Please reboot immediately for changes to take effect." })
        ShellResult(code = if (isSuccess) 0 else -1, input = extractRes.input, out = out)
    }
}