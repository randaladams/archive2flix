package com.randaladams.archive2flix

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.EnumSet
import java.util.concurrent.TimeUnit

/** A connection to the SMB share on the Pi. */
class Nas private constructor(
    private val client: SMBClient,
    private val conn: Connection,
    private val session: Session,
    private val share: DiskShare,
) : Closeable {

    companion object {
        /** Quick check (a few seconds) so we don't hang when away from home. */
        fun reachable(host: String, timeoutMs: Int = 4000): Boolean = try {
            Socket().use { it.connect(InetSocketAddress(host, 445), timeoutMs) }
            true
        } catch (e: IOException) {
            false
        }

        fun open(s: Settings): Nas {
            val cfg = SmbConfig.builder()
                .withTimeout(60, TimeUnit.SECONDS)
                .withSoTimeout(90, TimeUnit.SECONDS)
                .withSecurityProvider(BCSecurityProvider())
                .build()
            val client = SMBClient(cfg)
            try {
                val conn = client.connect(s.smbHost)
                val auth = if (s.smbUser.isBlank()) AuthenticationContext.guest()
                else AuthenticationContext(s.smbUser, s.smbPass.toCharArray(), s.smbDomain)
                val session = conn.authenticate(auth)
                val share = session.connectShare(s.smbShare) as? DiskShare
                    ?: throw IOException("'${s.smbShare}' is not a file share")
                return Nas(client, conn, session, share)
            } catch (e: Throwable) {
                runCatching { client.close() }
                throw e
            }
        }

        /** Human-readable result for the Settings "Test connection" button. */
        fun test(s: Settings): String {
            if (!s.nasConfigured) return "Enter the NAS address and share name first."
            if (!reachable(s.smbHost)) return "Can't reach ${s.smbHost} on port 445. Are you on your home Wi-Fi?"
            return try {
                open(s).use { nas ->
                    val folder = nas.join(s.smbPath)
                    val probe = nas.join(folder, ".archive2flix-test")
                    if (folder.isNotEmpty()) nas.mkdirs(folder)
                    nas.writeTiny(probe)
                    nas.delete(probe)
                    "Connected ✓ — can write to \\\\${s.smbHost}\\${s.smbShare}" +
                        (if (folder.isNotEmpty()) "\\$folder" else "")
                }
            } catch (e: Exception) {
                friendlyError(e, s)
            }
        }

        fun friendlyError(e: Throwable, s: Settings): String = when {
            e is SMBApiException -> when (e.status) {
                NtStatus.STATUS_LOGON_FAILURE -> "The NAS rejected the username or password."
                NtStatus.STATUS_BAD_NETWORK_NAME -> "No share named '${s.smbShare}' on the NAS."
                NtStatus.STATUS_ACCESS_DENIED -> "Access denied. Check that this user can write to the share."
                else -> "NAS error: ${e.status}"
            }
            else -> e.message ?: e.toString()
        }

        /** Errors that retrying won't fix (wrong password, wrong share name…). */
        fun isPermanent(e: Throwable) = e is SMBApiException && e.status in setOf(
            NtStatus.STATUS_LOGON_FAILURE,
            NtStatus.STATUS_BAD_NETWORK_NAME,
            NtStatus.STATUS_ACCESS_DENIED,
        )
    }

    fun join(vararg parts: String): String =
        parts.flatMap { it.split('/', '\\') }.filter { it.isNotBlank() }.joinToString("\\")

    fun mkdirs(path: String) {
        var cur = ""
        for (p in path.split('\\').filter { it.isNotBlank() }) {
            cur = if (cur.isEmpty()) p else "$cur\\$p"
            if (!share.folderExists(cur)) share.mkdir(cur)
        }
    }

    private fun remoteSize(path: String): Long? =
        if (share.fileExists(path)) share.getFileInformation(path).standardInformation.endOfFile else null

    private fun writeTiny(path: String) {
        share.openFile(path, EnumSet.of(AccessMask.GENERIC_WRITE), null, SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OVERWRITE_IF, null).use { f ->
            f.outputStream.use { it.write("ok".toByteArray()) }
        }
    }

    private fun delete(path: String) {
        if (share.fileExists(path)) share.rm(path)
    }

    /**
     * Copies a file to the share. Writes to "<name>.part" first and renames at the end, so the
     * Firestick app never sees a half-copied movie. Skips files already there with the same size.
     */
    suspend fun upload(local: File, remote: String, onProgress: suspend (Long) -> Unit) {
        if (remoteSize(remote) == local.length()) { onProgress(local.length()); return }
        val tmp = "$remote.part"
        share.openFile(tmp, EnumSet.of(AccessMask.GENERIC_WRITE), null, SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OVERWRITE_IF, null).use { f ->
            f.outputStream.use { out ->
                FileInputStream(local).use { input ->
                    val buf = ByteArray(1 shl 20)
                    var sent = 0L
                    var lastReport = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        sent += n
                        val now = System.currentTimeMillis()
                        if (now - lastReport > 1000) {
                            currentCoroutineContext().ensureActive()
                            onProgress(sent)
                            lastReport = now
                        }
                    }
                }
            }
        }
        if (remoteSize(tmp) != local.length()) throw IOException("Size check failed for ${local.name}")
        share.openFile(tmp, EnumSet.of(AccessMask.DELETE, AccessMask.GENERIC_WRITE), null, SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN, null).use { it.rename(remote, true) }
        onProgress(local.length())
    }

    override fun close() {
        runCatching { share.close() }
        runCatching { session.close() }
        runCatching { conn.close() }
        runCatching { client.close() }
    }
}
