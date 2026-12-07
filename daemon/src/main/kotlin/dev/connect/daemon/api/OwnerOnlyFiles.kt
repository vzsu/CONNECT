package dev.connect.daemon.api

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions

/**
 * Files only the current OS user can read: `0600` on POSIX, an owner-only ACL on Windows (local-api-cli.md).
 * Written to a temp file that is locked down *before* the secret goes in, then atomically moved into place.
 */
object OwnerOnlyFiles {
    fun write(target: Path, bytes: ByteArray) {
        Files.createDirectories(target.parent)
        val tmp = target.resolveSibling(target.fileName.toString() + ".tmp")
        Files.deleteIfExists(tmp)
        Files.createFile(tmp)
        restrict(tmp)
        Files.write(tmp, bytes)
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        restrict(target)
    }

    fun restrict(p: Path) {
        val posix = Files.getFileAttributeView(p, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
        if (posix != null) {
            posix.setPermissions(PosixFilePermissions.fromString("rw-------"))
            return
        }
        val acl = Files.getFileAttributeView(p, AclFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS) ?: return
        val owner = acl.owner
        acl.acl = listOf(
            AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                .setPermissions(AclEntryPermission.READ_DATA, AclEntryPermission.WRITE_DATA, AclEntryPermission.APPEND_DATA,
                    AclEntryPermission.READ_ATTRIBUTES, AclEntryPermission.WRITE_ATTRIBUTES, AclEntryPermission.READ_ACL,
                    AclEntryPermission.WRITE_ACL, AclEntryPermission.DELETE, AclEntryPermission.SYNCHRONIZE,
                    AclEntryPermission.READ_NAMED_ATTRS, AclEntryPermission.WRITE_NAMED_ATTRS)
                .build(),
        )
    }

    /** True if nobody but the owner can read [p]. */
    fun isOwnerOnly(p: Path): Boolean {
        val posix = Files.getFileAttributeView(p, PosixFileAttributeView::class.java)
        if (posix != null) return posix.readAttributes().permissions().map { it.name }.all { it.startsWith("OWNER_") }
        val acl = Files.getFileAttributeView(p, AclFileAttributeView::class.java) ?: return false
        return acl.acl.all { it.principal() == acl.owner }
    }
}
