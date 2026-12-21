package com.lightningkite.lightningserver.files

import com.lightningkite.lightningserver.BadRequestException
import com.lightningkite.lightningserver.LSError
import com.lightningkite.lightningserver.definition.*
import com.lightningkite.lightningserver.definition.builder.ServerBuilder
import com.lightningkite.lightningserver.encryption.Signer
import com.lightningkite.lightningserver.encryption.signerBlocking
import com.lightningkite.lightningserver.http.HttpStatus
import com.lightningkite.lightningserver.runtime.ServerRuntime
import com.lightningkite.lightningserver.runtime.engine
import com.lightningkite.lightningserver.runtime.now
import com.lightningkite.lightningserver.typed.registerTable
import com.lightningkite.services.data.Unsafe
import com.lightningkite.services.database.*
import com.lightningkite.services.files.*
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.modules.SerializersModule
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

/**
 * Holds what every early upload shares: the tokens, the ServerFile serializer, the tracking table and
 * its cleanup. It declares no endpoints of its own; [UploadEndpoints] modules declare those, each saying
 * where its files go.
 *
 * Include it once, listing every file system the server stores files in, then give each place that
 * accepts uploads its own [UploadEndpoints]:
 * ```kotlin
 * val uploads = path.path("uploads") include FileUploadBasis(Runtime { listOf(files(), media()) }, database, Runtime { listOf() })
 * val avatarUpload = path.path("users").path("avatar-upload") module UploadEndpoints(
 *     uploads,
 *     jail = Runtime { media().root.then("upload-jail") },
 *     ready = Runtime { media().root.then("uploaded") },
 *     folder = "users/avatars",
 *     auth = UserAuth.require(),
 * )
 * ```
 *
 * Flow:
 * - Client calls a [UploadEndpoints.upload] to obtain an [UploadTarget]: an upload URL and an [UnverifiedUploadToken].
 * - Client uploads the file (PUT) to uploadUrl.
 * - Client calls that module's [UploadEndpoints.verify], which scans the file and returns a token
 *   naming the scanned copy.
 * - Client includes that token as a serialized ServerFile in a later request.
 *
 * Gotchas:
 * - When file scanners are configured, verify is **required**, not an optimization: a token for an
 *   unscanned upload is rejected during deserialization. With no scanners configured there is nothing
 *   to scan, so the first token is already usable and verify is a no-op.
 * - A jail's file system must sign the references it issues whenever scanners are configured, and no
 *   unsigned file system may share its storage, or a client can name the jail file instead of verifying
 *   it. Both are checked on each upload and fail loudly; a CDN host aliasing a jail cannot be detected.
 * - Turning scanning on is not retroactive. Tokens minted while no scanners were configured name
 *   files the client uploaded straight to the ready location, and stay usable until they expire
 *   ([expiration]), so scanning only covers everything once the outstanding ones have aged out.
 * - Upload tokens are time-limited by [expiration]. Ensure your client uses them promptly.
 * - This installs the contextual ServerFile serializer, so a server should include only one basis.
 *
 * @param fileSystems Every file system whose files the server serializes. Each jail and ready location
 * must be on one of them.
 */
public class FileUploadBasis(
    public val fileSystems: Runtime<List<ExternalFileSystem>>,
    public val database: Runtime<Database>,
    public val fileScanner: Runtime<List<FileScanner>>,
    public val expiration: Duration = 1.days,
    public val foreignUrlHandling: Runtime<ForeignUrlHandling> = Runtime.Constant(ForeignUrlHandling.ERROR),
) : ServerBuilder() {

    @Deprecated(
        "Pass the file systems here and give each UploadEndpoints its own jail and ready locations.",
        ReplaceWith("FileUploadBasis(Runtime { listOf(files()) }, database, fileScanner, expiration, Runtime.Constant(foreignUrlHandling))"),
    )
    public constructor(
        files: Runtime<ExternalFileSystem>,
        database: Runtime<Database>,
        fileScanner: Runtime<List<FileScanner>>,
        jailFilePath: String = "upload-jail",
        filePath: String = "uploaded",
        expiration: Duration = 1.days,
        foreignUrlHandling: ForeignUrlHandling = ForeignUrlHandling.ERROR,
    ) : this(Runtime { listOf(files()) }, database, fileScanner, expiration, Runtime.Constant(foreignUrlHandling)) {
        legacyJail = Runtime { files().root.then(jailFilePath) }
        legacyReady = Runtime { files().root.then(filePath) }
    }

    // Only the deprecated constructor sets these, for the deprecated UploadEndpoints overloads.
    internal var legacyJail: Runtime<ExternalFile>? = null
        private set
    internal var legacyReady: Runtime<ExternalFile>? = null
        private set

    // Defines the table, registers it, and creates its once-per-deploy prepare task.
    private val uploadForNextRequestTable = database.registerTable<UploadForNextRequest>("UploadForNextRequest")

    // "-v2" because tokens became canonical references: a server still on the old format would accept a
    // new token's signature and misread its path, so mixed versions must reject each other instead.
    private val uploadSigner: Runtime<Signer> = secretBasis.signerBlocking("upload-files-v2")

    /** Mints and checks the tokens handed to clients. */
    public val tokens: Runtime<UploadTokens> =
        Runtime.Cached { UploadTokens(uploadSigner(), engine.clock, fileSystems()) }

    /**
     * Contextual serializer used for ServerFile values.
     *
     * It resolves this basis's tokens and nothing else: it holds no scanners and cannot name a jail
     * location, so it has no way to turn an unscanned upload into a usable ServerFile.
     *
     * That only closes the token path. A client can still submit a plain URL, which falls through to
     * [ExternalFileSystem.parseExternalUrl] - safe while the file system signs its URLs, and not safe
     * when it does not, since an unsigned backend accepts any path a client cares to name, jail
     * included. [prepare] refuses jails that are unsigned or reachable through an unsigned file system.
     */
    public val serializer: Runtime<ExternalServerFileSerializer> = Runtime.Cached {
        val tokens = tokens()
        val table = uploadForNextRequestTable()
        ExternalServerFileSerializer(
            fileSystems = fileSystems(),
            foreignUrlHandling = foreignUrlHandling(),
            resolveUpload = { raw ->
                when (val token = tokens.parseOrNull(raw)) {
                    null -> null

                    is UploadToken.Unscanned -> throw IllegalArgumentException(
                        "This file has not been scanned yet. Send its token to the verify endpoint and use what that returns."
                    )

                    is UploadToken.Scanned -> token.file.also { file ->
                        // The row exists only to keep the file alive until something claims it; now that
                        // something has, drop it so the cleanup task doesn't delete a file in use.
                        runBlocking {
                            table.deleteManyIgnoringOld(Condition { it.file eq file.serverFile })
                        }
                    }
                }
            },
        )
    }

    /**
     * Registers [serializer] as the contextual serializer for ServerFile so that endpoints and tests can
     * encode/decode values without having to pass a serializer explicitly.
     */
    override val externalSerialization: Runtime<SerializersModule> = Runtime.Cached {
        SerializersModule {
            contextual(ServerFile::class, serializer())
        }
    }

    internal val fileScanFailedError = LSError(
        http = HttpStatus.BadRequest.code,
        detail = "file-scan-failed",
        message = "The uploaded file was rejected by a file scanner.",
    )

    private fun newName(): String = "${Uuid.random()}.file"

    /**
     * Returns an upload URL and token for a new file under [folder], for building custom upload endpoints.
     *
     * The URL can be reused until it expires, so a client can replace the file after it was verified and
     * stored; prefer [prepareSingleUse]. Otherwise identical to it.
     */
    @Unsafe("The caller must authorize the request, and every argument must be chosen by the server")
    context(_: ServerRuntime)
    public suspend fun prepare(jail: ExternalFile, ready: ExternalFile, folder: String): UploadTarget {
        val (target, token) = prepareFile(jail, ready, folder, singleUse = false)
        val uploadUrl = target.uploadUrl(expiration)
        requireNoUnsignedFileSystemReaches(target, uploadUrl)
        return UploadTarget(uploadUrl = uploadUrl, token = token)
    }

    /**
     * Returns how to upload a new file under [folder], once, and its token, for building custom upload
     * endpoints.
     *
     * The client uploads into [jail]; verify promotes the scanned copy into [ready]. With no scanners
     * configured, the client uploads straight into [ready] instead.
     *
     * This does not authorize the caller, so prefer [UploadEndpoints], which does. A caller must authorize
     * the request itself, and must choose every argument on the server: they are signed into the token and
     * [verify] trusts them, so a location taken from the client lets the client place files anywhere in storage.
     *
     * @throws IllegalArgumentException if [folder] is not a valid folder (see [requireValidRelativeFolderPath]),
     * if [jail] or [ready] is on a file system missing from [fileSystems], or if scanners are configured and
     * the jail is unsigned or reachable through an unsigned file system.
     * @throws UnsupportedOperationException if the upload's file system cannot issue single-use uploads.
     */
    @Unsafe("The caller must authorize the request, and every argument must be chosen by the server")
    context(_: ServerRuntime)
    public suspend fun prepareSingleUse(jail: ExternalFile, ready: ExternalFile, folder: String): SingleUseUploadTarget {
        val (target, token) = prepareFile(jail, ready, folder, singleUse = true)
        val upload = target.uploadRequest(expiration)
        requireNoUnsignedFileSystemReaches(target, upload.url)
        return SingleUseUploadTarget(upload = upload, token = token)
    }

    /**
     * Chooses, records and signs the file a client will upload; everything but the upload itself.
     * [singleUse] says which kind of upload the caller will issue, which verify must know.
     */
    context(_: ServerRuntime)
    private suspend fun prepareFile(
        jail: ExternalFile,
        ready: ExternalFile,
        folder: String,
        singleUse: Boolean,
    ): Pair<ExternalFile, UnverifiedUploadToken> {
        requireValidRelativeFolderPath(folder)
        val systems = fileSystems()
        // By instance, not name: a same-named instance with other settings (signing off, say) would pass
        // a name check while tokens and URLs resolve through the listed one.
        for (location in listOf(jail, ready)) require(systems.any { it === location.fileSystem }) {
            "Upload location '$location' is on a file system missing from this basis's fileSystems: ${systems.map { it.name }}"
        }
        // With no scanners there is nothing to promote, so the client uploads straight to the
        // ready location and its token is born scanned.
        val nothingToScan = fileScanner().isEmpty()
        require(nothingToScan || jail.fileSystem.referencesAreUnforgeable) {
            "File scanning cannot be enforced on file system '${jail.fileSystem.name}': it does not sign " +
                "the references it issues, so a client could name the unscanned jail file directly " +
                "rather than going through the verify endpoint. Give it a signedUrlDuration, or " +
                "configure no scanners."
        }
        val target = (if (nothingToScan) ready else jail).then(folder, newName())
        // One instant for both, because a token must never outlive its file's row: past that, cleanup
        // may delete a file the token could still get stored as.
        val expires = now().plus(expiration)
        uploadForNextRequestTable().insertOne(UploadForNextRequest(expires = expires, file = target.serverFile))
        val token = if (nothingToScan) UploadToken.Scanned(target)
        else UploadToken.Unscanned(target, promoteTo = ready.then(folder), singleUse = singleUse)
        return target to UnverifiedUploadToken(tokens().sign(token, expires))
    }

    /**
     * The serializer accepts a URL from any listed file system, and an unsigned one sharing a jail's
     * storage (two settings on one bucket, say) would accept a jail file's URL. Probes with the URLs the
     * client is given. This cannot catch storage reached under a different URL, such as a CDN host for
     * the same bucket.
     */
    context(_: ServerRuntime)
    private fun requireNoUnsignedFileSystemReaches(target: ExternalFile, uploadUrl: String) {
        if (fileScanner().isEmpty()) return
        for (system in fileSystems().filter { !it.referencesAreUnforgeable }) {
            for (url in listOf(uploadUrl, target.signedUrl)) require(system.parseExternalUrl(url.substringBefore('?')) == null) {
                "Unsigned file system '${system.name}' accepts URLs for jail files on " +
                    "'${target.fileSystem.name}', so a client could submit an unscanned upload as a usable file. " +
                    "Keep jails on storage no unsigned file system can reach."
            }
        }
    }

    /**
     * Scans the file [upload] names and promotes it to the ready folder chosen when it was prepared, for
     * building custom verify endpoints.
     *
     * The promoted file's extension matches the content type the client uploaded with, or is `.file` when
     * that type has no known extension.
     *
     * The returned [ServerFile]'s location is the scanned token, not a URL, so it **must** be encoded with
     * [DirectServerFileSerializer], e.g. as the `outputType` of an `explicitApiHttpHandler`. The contextual
     * serializer would send a signed URL instead: the client could use it, but the server never claims
     * the upload, so the cleanup task deletes the file once [expiration] passes.
     *
     * Retrying is safe and returns the same file: an already verified token comes back unchanged, and
     * verifying the same unscanned token again returns the file the first verify promoted, without copying
     * or scanning again - even if the client has since re-uploaded to the jail. The scanned token is valid
     * until the original upload token's expiry.
     *
     * @throws BadRequestException if [upload] is not a token this basis issued, or a file scanner rejects the file.
     */
    @Unsafe("The returned ServerFile must be serialized with DirectServerFileSerializer")
    context(_: ServerRuntime)
    public suspend fun verify(upload: UnverifiedUploadToken): ServerFile {
        val parsed = when (val token = tokens().parseOrNull(upload.raw) ?: throw BadRequestException("Not an upload token.")) {
            is UploadToken.Scanned -> return ServerFile(upload.raw)
            is UploadToken.Unscanned -> token
        }

        val table = uploadForNextRequestTable()
        // The token was signed with this row's expiry and has not expired, so cleanup has not taken the row.
        val jailRow = table.findOne(Condition { it.file eq parsed.file.serverFile })
            ?: throw IllegalStateException("No upload row for ${parsed.file}")

        // Verified before, but the client never got the answer. Promoting again would hand the
        // client a second file and leave the first, which it may already have stored, to cleanup.
        jailRow.promotedTo?.let { earlier ->
            val file = ExternalFile.Parser(fileSystems()).parse(earlier.location)
            return ServerFile(tokens().sign(UploadToken.Scanned(file), jailRow.expires))
        }

        // Every file below is recorded before it is created. The cleanup task collects by
        // row, so a crash anywhere leaves tracked files rather than orphans.
        suspend fun track(file: ExternalFile) = table.insertOne(
            UploadForNextRequest(expires = now().plus(expiration), file = file.serverFile)
        )

        val uploaded = parsed.file.head() ?: throw BadRequestException("Nothing has been uploaded for this token yet.")

        // The scan must cover bytes no client can change afterwards, since those are what get promoted.
        // A single-use upload can't change once it appears (ExternalFileSystem.uploadRequest's contract),
        // so it is scanned where it lies. A reusable upload URL leaves the jail file writable, so a
        // staging copy beside it is scanned instead: no URL is ever issued for that name, which relies on
        // upload URLs being scoped to a single file. Either way the scanned file is in the jail, never in
        // ready, which may be public.
        val scanned = if (parsed.singleUse) parsed.file else parsed.file.withAlteredName { newName() }.also { staging ->
            track(staging)
            parsed.file.copyTo(staging)
        }
        try {
            fileScanner().scan(scanned)
        } catch (e: FileScanException) {
            // A scanner rejecting the file is the client's fault, not ours. What was scanned is left
            // for the cleanup task.
            throw BadRequestException(
                detail = fileScanFailedError.detail,
                message = e.message ?: fileScanFailedError.message,
                cause = e,
            )
        }

        // A fresh server-chosen name, so nothing the client can write ever aliases a certified file.
        // MediaType.extension returns "unknown" for types it has no mapping for.
        val extension = uploaded.type.extension.takeUnless { it == "unknown" } ?: "file"
        val safe = parsed.promoteTo.then("${Uuid.random()}.$extension")
        track(safe)
        scanned.copyTo(safe)
        // Two verifies racing can both get here; each returns its own valid file, and the last
        // one recorded is what later retries get.
        table.updateOne(
            Condition { it._id eq jailRow._id },
            Modification { it.promotedTo assign safe.serverFile },
        )

        // The jail and staging copies are deliberately left in place: their rows expire and the
        // cleanup task collects them. Signed until the jail row's expiry, which precedes the
        // promoted row's, so the token cannot outlive its file's row.
        return ServerFile(tokens().sign(UploadToken.Scanned(safe), jailRow.expires))
    }

    /**
     * Daily cleanup of expired uploads. Removes database entries and attempts to delete the associated file.
     */
    public val cleanupSchedule: ScheduledTask = path.path("cleanupUploads") bind ScheduledTask(frequency = 1.days) {
        uploadForNextRequestTable().deleteMany(UploadForNextRequest.expires lt now()).forEach {
            try {
                it.file.externalFile.delete()
            } catch (e: Exception) {
                // TODO: Should this re-add the file to the table?
                logger.error(e) { "Failed to delete file during cleanup: ${it.file.location.substringBefore("?")}" }
            }
        }
    }
}
