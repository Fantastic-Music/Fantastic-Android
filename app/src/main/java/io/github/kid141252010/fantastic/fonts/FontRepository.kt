package io.github.kid141252010.fantastic.fonts

import android.content.Context
import android.content.pm.PackageManager
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import android.util.Log
import io.github.kid141252010.fantastic.BuildConfig
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** A stamp is reusable only for the same immutable object in app-private storage. */
@Serializable
private data class FontStamp(val inode: Long, val seconds: Long, val nanos: Long)

@Serializable
private data class FontIndex(val version: Long, val verified: Map<String, FontStamp>)

internal class FontRepository(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val status = MutableStateFlow<FontState>(FontState.Checking)
    val state = status.asStateFlow()
    private val root = File(context.noBackupFilesDir, "fonts")
    private val objects = File(root, "objects")
    private val staging = File(root, "staging")
    private val index = AtomicFile(File(root, "index.json"))
    private val json = Json { ignoreUnknownKeys = true }
    private val full = BuildConfig.FLAVOR == "full"

    init { start() }

    fun retry() {
        val failed = status.value as? FontState.Failed ?: return
        if (status.compareAndSet(failed, FontState.Checking)) start()
    }

    private fun start() {
        scope.launch {
            status.value = try {
                prepare()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: IOException) {
                failure(error)
            } catch (error: ErrnoException) {
                failure(error)
            } catch (error: IllegalArgumentException) {
                failure(error)
            } catch (error: IllegalStateException) {
                failure(error)
            }
        }
    }

    private fun failure(error: Exception): FontState {
        Log.e("FantasticFonts", "Cannot prepare local fonts", error)
        if (!full) return FontState.NeedsFull(false)
        val noSpace = generateSequence<Throwable>(error) { it.cause }.any {
            it is ErrnoException && it.errno == OsConstants.ENOSPC || it.message?.contains("ENOSPC") == true
        }
        return FontState.Failed(noSpace)
    }

    private fun prepare(): FontState {
        val pack = context.assets.open("am-fonts/manifest.json").bufferedReader().use {
            json.decodeFromString<FontPack>(it.readText())
        }
        require(pack.schema == 1 && pack.version > 0 && pack.count == pack.fonts.size)
        val saved = readIndex()
        // Only a Full install that finished all files and face validation can authorize Lite.
        if (!full && saved?.version != pack.version) return FontState.NeedsFull(isFreshInstall())
        val verified = mutableMapOf<String, FontStamp>()
        val missing = mutableListOf<FontSpec>()
        val buffer by lazy { ByteArray(64 * 1024) }
        for (spec in pack.fonts) {
            val file = objectFile(spec)
            if (file.isFile && file.length() == spec.bytes) {
                val stamp = stamp(file)
                // Covers old downloaded PingFang, completed files after interruption, and changed metadata.
                if (saved?.verified?.get(spec.sha256) == stamp || matches(file, spec, buffer)) {
                    verified[spec.sha256] = stamp
                    continue
                }
            }
            if (!full) return FontState.NeedsFull(false)
            missing += spec
        }
        if (full) {
            staging.listFiles()?.forEach { it.delete() }
            if (missing.isNotEmpty()) {
                if (!objects.mkdirs() && !objects.isDirectory || !staging.mkdirs() && !staging.isDirectory) {
                    throw IOException("Cannot create font directories")
                }
                val total = missing.sumOf { it.bytes }
                if (root.usableSpace < total) return FontState.Failed(true)
                var written = 0L
                var percent = 0
                status.value = FontState.Preparing(0)
                for (spec in missing) {
                    install(spec, buffer) { count ->
                        written += count
                        val next = (written * 100 / total).toInt().coerceAtMost(99)
                        if (next != percent) {
                            percent = next
                            status.value = FontState.Preparing(next)
                        }
                    }
                    verified[spec.sha256] = stamp(objectFile(spec))
                }
            }
        }
        val snapshot = FontSnapshot.load(pack, ::objectFile)
        val next = FontIndex(pack.version, verified)
        if (next != saved) commitIndex(next)
        if (full && next != saved) {
            objects.listFiles()?.forEach { if (it.name.removeSuffix(".font") !in verified) it.delete() }
            AtomicFile(File(root, "trusted-catalog.json")).delete()
        }
        if (missing.isNotEmpty()) status.value = FontState.Preparing(100)
        return FontState.Ready(snapshot)
    }

    private fun objectFile(spec: FontSpec) = File(objects, spec.sha256 + ".font")

    private fun stamp(file: File): FontStamp {
        val stat = Os.stat(file.path)
        return FontStamp(stat.st_ino, stat.st_ctim.tv_sec, stat.st_ctim.tv_nsec)
    }

    private fun matches(file: File, spec: FontSpec, buffer: ByteArray): Boolean {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.hex() == spec.sha256
    }

    private fun install(spec: FontSpec, buffer: ByteArray, progress: (Int) -> Unit) {
        val temp = File(staging, spec.sha256 + ".part")
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            context.assets.open("am-fonts/${spec.file}").use { input ->
                temp.outputStream().use { output ->
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                        progress(count)
                    }
                    output.fd.sync()
                }
            }
            check(temp.length() == spec.bytes && digest.hex() == spec.sha256) { "Invalid asset: ${spec.file}" }
            Os.rename(temp.path, objectFile(spec).path)
        } finally {
            temp.delete()
        }
    }

    private fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it) }

    private fun readIndex(): FontIndex? = try {
        json.decodeFromString<FontIndex>(index.readFully().toString(Charsets.UTF_8))
    } catch (_: FileNotFoundException) {
        null
    } catch (_: SerializationException) {
        // The old download manager's index isn't a committed offline pack.
        null
    }

    private fun commitIndex(next: FontIndex) {
        val bytes = json.encodeToString(next).toByteArray()
        val output = index.startWrite()
        try {
            output.write(bytes)
            output.fd.sync()
            index.finishWrite(output)
        } catch (error: IOException) {
            index.failWrite(output)
            throw error
        }
        // AtomicFile can log a failed rename without throwing. Never report a usable upgrade prematurely.
        check(index.readFully().contentEquals(bytes)) { "Font index was not committed" }
    }

    @Suppress("DEPRECATION")
    private fun isFreshInstall(): Boolean {
        val info = try {
            context.packageManager.getPackageInfo(context.packageName, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            return false
        }
        if (info.firstInstallTime <= 0 || info.firstInstallTime != info.lastUpdateTime) return false
        // Restored data may exist even with a new install timestamp. Unknown means repair, never uninstall.
        return context.noBackupFilesDir.list()?.isEmpty() == true &&
            context.filesDir.list()?.all { it == "profileinstaller_profileWrittenFor_lastUpdateTime.dat" } == true &&
            listOf("shared_prefs", "databases").all { name ->
                val directory = File(context.dataDir, name)
                !directory.exists() || directory.list()?.isEmpty() == true
            }
    }
}
