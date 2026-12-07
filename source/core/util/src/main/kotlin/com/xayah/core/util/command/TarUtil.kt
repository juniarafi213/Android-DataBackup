package com.xayah.core.util.command

import com.xayah.core.common.util.toSpaceString
import com.xayah.core.common.util.trim
import com.xayah.core.util.SymbolUtil
import com.xayah.core.util.model.ShellResult

object Tar {
    private suspend fun execute(vararg args: String): ShellResult = BaseUtil.execute("tar", *args)

    suspend fun compressInCur(cur: String, src: String, dst: String, extra: String): ShellResult {
        // Move to $cur path.
        BaseUtil.execute("cd", cur)

        // Compress
        val result = if (extra.isEmpty()) {
            // tar --totals -cpf - $src > "$dst"
            execute(
                "--totals",
                "-cpf",
                "- $src",
                ">",
                "${SymbolUtil.QUOTE}$dst${SymbolUtil.QUOTE}",
            )
        } else {
            // tar --totals -cpf - $src | $extra > "$dst"
            execute(
                "--totals",
                "-cpf",
                "- $src",
                "|",
                extra,
                ">",
                "${SymbolUtil.QUOTE}$dst${SymbolUtil.QUOTE}",
            )
        }

        // Move back
        BaseUtil.execute("cd", "/")

        return result
    }

    suspend fun compress(exclusionList: List<String>, h: String, srcDir: String, src: String, dst: String, extra: String): ShellResult =
        run {
            val exclusion = exclusionList.trim().map { "--exclude=$it" }.toSpaceString()
            if (extra.isEmpty()) {
                // tar --totals "$exclusion" $h -cpf - -C "$srcDir" -- "$src" > "$dst"
                execute(
                    "--totals",
                    exclusion,
                    h,
                    "-cpf",
                    "-",
                    "-C",
                    "${SymbolUtil.QUOTE}$srcDir${SymbolUtil.QUOTE}",
                    "--",
                    "${SymbolUtil.QUOTE}$src${SymbolUtil.QUOTE}",
                    ">",
                    "${SymbolUtil.QUOTE}$dst${SymbolUtil.QUOTE}",
                )
            } else {
                // tar --totals "$exclusion" $h -cpf - -C "$srcDir" -- "$src" | $extra > "$dst"
                execute(
                    "--totals",
                    exclusion,
                    h,
                    "-cpf",
                    "-",
                    "-C",
                    "${SymbolUtil.QUOTE}$srcDir${SymbolUtil.QUOTE}",
                    "--",
                    "${SymbolUtil.QUOTE}$src${SymbolUtil.QUOTE}",
                    "|",
                    extra,
                    ">",
                    "${SymbolUtil.QUOTE}$dst${SymbolUtil.QUOTE}",
                )
            }
        }

    suspend fun test(src: String, extra: String): ShellResult = if (extra.isEmpty()) {
        // tar -tf "$src" > /dev/null 2>&1
        execute(
            "-tf",
            "${SymbolUtil.QUOTE}$src${SymbolUtil.QUOTE}",
            ">",
            "/dev/null",
            "2>&1",
        )
    } else {
        // zstd -d -c "$src" | tar -tf - > /dev/null 2>&1
        BaseUtil.execute(
            "zstd",
            "-d",
            "-c",
            "${SymbolUtil.QUOTE}$src${SymbolUtil.QUOTE}",
            "|",
            "tar",
            "-tf",
            "-",
            ">",
            "/dev/null",
            "2>&1",
        )
    }

    suspend fun decompress(src: String, dst: String, extra: String): ShellResult = run {
        if (extra.isEmpty()) {
            // tar --totals -xmpf "$src" -C "$dst"
            execute(
                "--totals",
                "-xmpf",
                "${SymbolUtil.QUOTE}$src${SymbolUtil.QUOTE}",
                "-C",
                "${SymbolUtil.QUOTE}$dst${SymbolUtil.QUOTE}",
            )
        } else {
            // zstd -d -c "$src" | tar --totals -xmpf - -C "$dst"
            BaseUtil.execute(
                "zstd",
                "-d",
                "-c",
                "${SymbolUtil.QUOTE}$src${SymbolUtil.QUOTE}",
                "|",
                "tar",
                "--totals",
                "-xmpf",
                "-",
                "-C",
                "${SymbolUtil.QUOTE}$dst${SymbolUtil.QUOTE}",
            )
        }
    }

    suspend fun decompress(exclusionList: List<String>, clear: String, m: Boolean, src: String, dst: String, extra: String): ShellResult = run {
        val exclusion = exclusionList.trim().map { "--exclude=$it" }.toSpaceString()
        if (extra.isEmpty()) {
            // tar --totals "$exclusion" $clear -xmpf "$src" -C "$dst"
            execute(
                "--totals",
                exclusion,
                clear,
                if (m) "-xmpf" else "-xpf",
                "${SymbolUtil.QUOTE}$src${SymbolUtil.QUOTE}",
                "-C",
                "${SymbolUtil.QUOTE}$dst${SymbolUtil.QUOTE}",
            )
        } else {
            // zstd -d -c "$src" | tar --totals "$exclusion" $clear -xmpf - -C "$dst"
            BaseUtil.execute(
                "zstd",
                "-d",
                "-c",
                "${SymbolUtil.QUOTE}$src${SymbolUtil.QUOTE}",
                "|",
                "tar",
                "--totals",
                exclusion,
                clear,
                "-xmpf",
                "-",
                "-C",
                "${SymbolUtil.QUOTE}$dst${SymbolUtil.QUOTE}",
            )
        }
    }

    fun buildCompressInCurStdoutCommand(cur: String, src: String, extra: String): String {
        val tarCmd = "cd ${SymbolUtil.QUOTE}$cur${SymbolUtil.QUOTE} && tar --totals -cpf - $src"
        return if (extra.isEmpty()) tarCmd else "$tarCmd | $extra"
    }

    fun buildCompressStdoutCommand(exclusionList: List<String>, h: String, srcDir: String, src: String, extra: String): String {
        val exclusion = exclusionList.trim().map { "--exclude=$it" }.toSpaceString()
        val parts = listOf("tar", "--totals", exclusion, h, "-cpf", "-", "-C", "${SymbolUtil.QUOTE}$srcDir${SymbolUtil.QUOTE}", "--", "${SymbolUtil.QUOTE}$src${SymbolUtil.QUOTE}")
            .trim()
            .toSpaceString()
        return if (extra.isEmpty()) parts else "$parts | $extra"
    }

    fun buildDecompressStdinCommand(dst: String, extra: String): String {
        val tarCmd = "tar --totals -xmpf - -C ${SymbolUtil.QUOTE}$dst${SymbolUtil.QUOTE}"
        return if (extra.isEmpty()) tarCmd else "zstd -d -c - | $tarCmd"
    }

    fun buildDecompressStdinCommand(exclusionList: List<String>, clear: String, m: Boolean, dst: String, extra: String): String {
        val exclusion = exclusionList.trim().map { "--exclude=$it" }.toSpaceString()
        val xFlag = if (m) "-xmpf" else "-xpf"
        val tarCmd = listOf("tar", "--totals", exclusion, clear, xFlag, "-", "-C", "${SymbolUtil.QUOTE}$dst${SymbolUtil.QUOTE}")
            .trim()
            .toSpaceString()
        return if (extra.isEmpty()) tarCmd else "zstd -d -c - | $tarCmd"
    }

    suspend fun compressPaths(srcDir: String, paths: List<String>, dst: String): ShellResult {
        val quotedPaths = paths.joinToString(" ") { "${SymbolUtil.QUOTE}$it${SymbolUtil.QUOTE}" }
        return execute(
            "--totals",
            "-cpf",
            "${SymbolUtil.QUOTE}$dst${SymbolUtil.QUOTE}",
            "-C",
            "${SymbolUtil.QUOTE}$srcDir${SymbolUtil.QUOTE}",
            "--",
            quotedPaths,
        )
    }

    suspend fun list(src: String): ShellResult = execute(
        "-tf",
        "${SymbolUtil.QUOTE}$src${SymbolUtil.QUOTE}",
    )

    suspend fun extract(src: String, dst: String): ShellResult = execute(
        "--totals",
        "-xpf",
        "${SymbolUtil.QUOTE}$src${SymbolUtil.QUOTE}",
        "-C",
        "${SymbolUtil.QUOTE}$dst${SymbolUtil.QUOTE}",
    )
}
