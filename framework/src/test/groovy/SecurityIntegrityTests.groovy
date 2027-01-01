/*
 * This software is in the public domain under CC0 1.0 Universal plus a
 * Grant of Patent License.
 */
import org.moqui.Moqui
import org.moqui.context.ArtifactAuthorizationException
import org.moqui.context.ExecutionContext
import org.moqui.impl.context.ExecutionContextFactoryImpl
import org.moqui.impl.context.WebFacadeImpl
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Unroll

import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SecurityIntegrityTests extends Specification {
    @Shared ExecutionContext ec
    @Shared ExecutionContextFactoryImpl ecfi

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ecfi = ((org.moqui.impl.context.ExecutionContextImpl) ec).ecfi
        SecurityTestSupport.ensureUsers(ec)
    }
    def cleanupSpec() { SecurityTestSupport.logout(ec); ec.destroy() }

    def "component zip with path traversal is rejected"() {
        expect:
        zipSlipRejected("../sec-zipslip-pwned.txt", new File(System.getProperty("java.io.tmpdir"), "sec-zipslip-pwned.txt"))
    }

    def "component zip with nested parent segments is rejected"() {
        expect:
        zipSlipRejected("foo/../../sec-zipslip-nested.txt",
                new File(System.getProperty("java.io.tmpdir"), "sec-zipslip-nested.txt"))
    }

    def "component zip with absolute entry stays under the target directory"() {
        // new File(targetDir, "/abs/path") resolves under targetDir, so this proves the entry is contained
        // rather than that it is rejected; the file must never land at the absolute path.
        expect:
        zipSlipRejected("/tmp/sec-zipslip-abs.txt", new File("/tmp/sec-zipslip-abs.txt"))
    }

    /** Positive control: a well-formed component zip expands and is accepted.
     * Without this, an implementation that refused every zip would pass all of the zip-slip proofs. */
    def "component zip with contained entries expands"() {
        given:
        File dir = Files.createTempDirectory("sec-zipok").toFile()
        File zipFile = new File(dir, "goodcomp.zip")
        ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zipFile))
        zos.putNextEntry(new ZipEntry("goodcomp/component.xml"))
        zos.write('<component name="goodcomp" version="1.0.0"/>'.getBytes("UTF-8"))
        zos.closeEntry()
        zos.putNextEntry(new ZipEntry("goodcomp/data.txt"))
        zos.write("contained".getBytes("UTF-8"))
        zos.closeEntry()
        zos.close()
        when:
        def compInfo = new ExecutionContextFactoryImpl.ComponentInfo(zipFile.toURI().toString(), ecfi)
        File expanded = new File(dir, "goodcomp/data.txt")
        then:
        noExceptionThrown()
        compInfo != null
        expanded.exists()
        expanded.getText("UTF-8") == "contained"
        cleanup:
        expanded.delete()
        new File(dir, "goodcomp/component.xml").delete()
        new File(dir, "goodcomp").delete()
        zipFile.delete()
        dir.delete()
    }

    private boolean zipSlipRejected(String entryName, File outside) {
        File dir = Files.createTempDirectory("sec-zipslip").toFile()
        File zipFile = new File(dir, "evil.zip")
        ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zipFile))
        zos.putNextEntry(new ZipEntry(entryName))
        zos.write("pwned".getBytes("UTF-8"))
        zos.closeEntry()
        zos.close()
        if (outside.exists()) outside.delete()
        Exception thrown = null
        try {
            new ExecutionContextFactoryImpl.ComponentInfo(zipFile.toURI().toString(), ecfi)
        } catch (Exception e) {
            thrown = e
        }
        // The file not being written outside is the real assertion. Require the zip-slip guard message too when a
        // traversal was attempted: ComponentInfo also throws later ("Could not find component directory") for any
        // zip that does not contain a component directory, so "it threw" alone proves nothing.
        boolean containsOutside = outside.exists()
        boolean ok = !containsOutside
        if (ok && entryName.contains("..")) {
            ok = thrown != null && thrown instanceof IllegalArgumentException &&
                    thrown.message != null && thrown.message.contains("Zip entry")
        }
        zipFile.delete()
        dir.delete()
        if (outside.exists()) outside.delete()
        return ok
    }

    def "MNode parseText does not expand external entities"() {
        given:
        File secret = java.nio.file.Files.createTempFile("sec-xxe", ".txt").toFile()
        secret.write("XXE_SECRET_MARKER")
        String xml = """<?xml version="1.0"?>
<!DOCTYPE foo [<!ENTITY xxe SYSTEM "${secret.toURI()}">]>
<root>&xxe;</root>
"""
        when:
        // must parse successfully; "it threw" would also pass for a parser that rejects all DOCTYPEs
        org.moqui.util.MNode node = org.moqui.util.MNode.parseText("xxe-test", xml)
        String text = ((node?.getText() ?: "") + (node != null ? node.toString() : ""))
        then:
        noExceptionThrown()
        node != null
        node.attribute("nonexistent") == null
        !text.contains("XXE_SECRET_MARKER")
        cleanup:
        secret.delete()
    }

    def "MNode parse of a stream does not expand external entities"() {
        given:
        File secret = java.nio.file.Files.createTempFile("sec-xxe", ".txt").toFile()
        secret.write("XXE_SECRET_MARKER")
        File xmlFile = java.nio.file.Files.createTempFile("sec-xxe-doc", ".xml").toFile()
        // NOTE: an external entity reference inside an attribute value is rejected outright by the parser
        // ("The external entity reference "&xxe;" is not permitted in an attribute value"), so only element
        // content is exercised here.
        xmlFile.setText("""<?xml version="1.0"?>
<!DOCTYPE foo [<!ENTITY xxe SYSTEM "${secret.toURI()}">]>
<root><a>&xxe;</a><b>plain</b></root>
""", "UTF-8")
        when:
        // this is the path real config and data loading uses
        org.moqui.util.MNode node = org.moqui.util.MNode.parse(xmlFile.getPath(), new FileInputStream(xmlFile))
        String text = node != null ? node.toString() : ""
        then:
        noExceptionThrown()
        node != null
        node.first("a") != null
        !text.contains("XXE_SECRET_MARKER")
        cleanup:
        xmlFile.delete()
        secret.delete()
    }

    def "MNode parse does not load an external DTD subset"() {
        given:
        File secret = java.nio.file.Files.createTempFile("sec-xxe", ".txt").toFile()
        secret.write("XXE_SECRET_MARKER")
        File dtd = java.nio.file.Files.createTempFile("sec-xxe-dtd", ".dtd").toFile()
        dtd.setText('<!ENTITY xxe SYSTEM "' + secret.toURI() + '">', "UTF-8")
        File xmlFile = java.nio.file.Files.createTempFile("sec-xxe-ext", ".xml").toFile()
        xmlFile.setText("""<?xml version="1.0"?>
<!DOCTYPE foo SYSTEM "${dtd.toURI()}">
<root><a>&xxe;</a></root>
""", "UTF-8")
        when:
        org.moqui.util.MNode node = org.moqui.util.MNode.parse(xmlFile)
        String text = node != null ? node.toString() : ""
        then:
        noExceptionThrown()
        node != null
        !text.contains("XXE_SECRET_MARKER")
        cleanup:
        xmlFile.delete()
        dtd.delete()
        secret.delete()
    }

    def "create UserAccount is not allow-remote"() {
        when:
        def sd = ecfi.serviceFacade.getServiceDefinition("org.moqui.impl.UserServices.create#UserAccount")
        then:
        sd != null
        !sd.allowRemote
    }

    def "update Password is not allow-remote"() {
        when:
        def sd = ecfi.serviceFacade.getServiceDefinition("org.moqui.impl.UserServices.update#Password")
        then:
        sd != null
        !sd.allowRemote
    }

    def "reset Password is anonymous-all and allow-remote"() {
        // Current design: remote password reset exists. Catalog documents this; proofs cover enumeration separately.
        when:
        def sd = ecfi.serviceFacade.getServiceDefinition("org.moqui.impl.UserServices.reset#Password")
        then:
        sd != null
        sd.allowRemote
        sd.authenticate == "anonymous-all"
    }

    def "ElFinder hashed path cannot walk above resourceRoot"() {
        given:
        def conn = new org.moqui.impl.util.ElFinderConnector(ec, "dbresource://mantle/content", "v0_")
        when:
        String locAbs = conn.getLocation(conn.hash("/etc/passwd"))
        String locOk = conn.getLocation(conn.hash("docs/readme.txt"))
        conn.getLocation(conn.hash("../secret"))
        then:
        locAbs == "dbresource://mantle/content/etc/passwd"
        !locAbs.contains("..")
        locOk == "dbresource://mantle/content/docs/readme.txt"
        thrown(org.moqui.impl.util.ElFinderConnector.TargetException)
    }

    @Unroll
    def "ElFinder joinUnderRoot rejects #label"() {
        given:
        def conn = new org.moqui.impl.util.ElFinderConnector(ec, root, "v0_")
        when:
        conn.joinUnderRoot(unhashed)
        then:
        thrown(org.moqui.impl.util.ElFinderConnector.TargetException)
        where:
        label                     | root                          | unhashed
        "parent segment"          | "dbresource://mantle/content" | "../secret"
        "nested parents"          | "dbresource://mantle/content" | "a/b/../../../secret"
        "backslash separators"    | "dbresource://mantle/content" | "..\\secret"
        "scheme-like segment"     | "dbresource://mantle/content" | "component://webroot/screen"
        "other scheme segment"    | "dbresource://mantle/content" | "file:/etc/passwd"
        "traversal in the middle" | "dbresource://mantle/content" | "docs/../../secret"
        "file root parent"        | "file:runtime"                | "../conf/MoquiProductionConf.xml"
    }

    @Unroll
    def "ElFinder joinUnderRoot keeps #label under the root"() {
        given:
        def conn = new org.moqui.impl.util.ElFinderConnector(ec, root, "v0_")
        when:
        String loc = conn.joinUnderRoot(unhashed)
        then:
        loc == expected
        loc.startsWith(root)
        !loc.contains("..")
        where:
        label                     | root                          | unhashed                              | expected
        "absolute path"           | "dbresource://mantle/content" | "/etc/passwd"                         | "dbresource://mantle/content/etc/passwd"
        "dot segment"             | "dbresource://mantle/content" | "./docs/readme.txt"                   | "dbresource://mantle/content/docs/readme.txt"
        "empty"                   | "dbresource://mantle/content" | ""                                    | "dbresource://mantle/content"
        "root slash"              | "dbresource://mantle/content" | "/"                                   | "dbresource://mantle/content"
        "root sentinel"           | "dbresource://mantle/content" | "root"                                | "dbresource://mantle/content"
    }

    def "ElFinder malformed target hash is errFileNotFound, never the root"() {
        given:
        def conn = new org.moqui.impl.util.ElFinderConnector(ec, "dbresource://mantle/content", "v0_")
        when:
        ec.context.cmd = "rm"
        ec.context.target = "v0_"
        ec.context.otherParameters = [targets: ["zz", conn.hash("../secret")]]
        conn.runCommand()
        then:
        ec.context.responseMap?.error == "errFileNotFound"
        cleanup:
        ec.context.remove("cmd")
        ec.context.remove("target")
        ec.context.remove("otherParameters")
        ec.context.remove("responseMap")
    }

    def "ElFinder rm, rename and put are refused on the root"() {
        given:
        def conn = new org.moqui.impl.util.ElFinderConnector(ec, "dbresource://mantle/content", "v0_")
        when:
        ec.context.cmd = cmd
        ec.context.target = conn.hash("root")
        ec.context.otherParameters = [targets: [conn.hash("root")], name: "x", content: "x"]
        conn.runCommand()
        then:
        ec.context.responseMap?.error
        cleanup:
        ec.context.remove("cmd")
        ec.context.remove("target")
        ec.context.remove("otherParameters")
        ec.context.remove("responseMap")
        where:
        cmd << ["rm", "rename", "put"]
    }

    def "ElFinder joinUnderRoot allows a normal nested path"() {
        // positive control: the block above must not be passing because everything is flattened to the root
        given:
        def conn = new org.moqui.impl.util.ElFinderConnector(ec, "dbresource://mantle/content", "v0_")
        expect:
        conn.joinUnderRoot("docs/readme.txt") == "dbresource://mantle/content/docs/readme.txt"
        conn.joinUnderRoot("/docs/nested/readme.txt") == "dbresource://mantle/content/docs/nested/readme.txt"
    }

    def "ElFinder round-trips a hashed path"() {
        given:
        def conn = new org.moqui.impl.util.ElFinderConnector(ec, "dbresource://mantle/content", "v0_")
        when:
        String hashed = conn.hash("docs/readme.txt")
        then:
        conn.getLocation(hashed) == "dbresource://mantle/content/docs/readme.txt"
        conn.getPathRelativeToRoot(conn.getLocation(hashed)) == "docs/readme.txt"
        conn.isRoot(conn.getLocation(conn.hash("root")))
    }

    def "ElFinder dbresource roots stay writable in production"() {
        given:
        String oldPurpose = System.getProperty("instance_purpose")
        System.setProperty("instance_purpose", "production")
        def conn = new org.moqui.impl.util.ElFinderConnector(ec, "dbresource://mantle/content", "v0_")
        expect:
        !conn.writesRestricted()
        cleanup:
        if (oldPurpose != null) System.setProperty("instance_purpose", oldPurpose)
        else System.clearProperty("instance_purpose")
    }

    def "ElFinder write commands are refused on component roots in production"() {
        given:
        String oldPurpose = System.getProperty("instance_purpose")
        System.setProperty("instance_purpose", "production")
        def conn = new org.moqui.impl.util.ElFinderConnector(ec, "component://webroot", "v0_")
        when:
        ec.context.cmd = "put"
        ec.context.target = conn.hash("screen/webroot/sec_elfinder_probe.xml")
        ec.context.otherParameters = [content: "<screen/>"]
        conn.runCommand()
        then:
        conn.writesRestricted()
        ec.context.responseMap?.error
        cleanup:
        if (oldPurpose != null) System.setProperty("instance_purpose", oldPurpose)
        else System.clearProperty("instance_purpose")
        ec.context.remove("cmd")
        ec.context.remove("target")
        ec.context.remove("otherParameters")
        ec.context.remove("responseMap")
    }

    def "ElFinder write commands are refused on file roots in production"() {
        given:
        String oldPurpose = System.getProperty("instance_purpose")
        System.setProperty("instance_purpose", "production")
        def conn = new org.moqui.impl.util.ElFinderConnector(ec, "file:runtime", "v0_")
        when:
        ec.context.cmd = "mkdir"
        ec.context.target = conn.hash("root")
        ec.context.otherParameters = [name: "sec_elfinder_probe_dir"]
        conn.runCommand()
        then:
        conn.writesRestricted()
        ec.context.responseMap?.error
        cleanup:
        if (oldPurpose != null) System.setProperty("instance_purpose", oldPurpose)
        else System.clearProperty("instance_purpose")
        ec.context.remove("cmd")
        ec.context.remove("target")
        ec.context.remove("otherParameters")
        ec.context.remove("responseMap")
    }

    def "ElFinder mkdir name parent segment is rejected"() {
        expect:
        org.moqui.impl.util.ElFinderConnector.safeEntryName("..") == null
        org.moqui.impl.util.ElFinderConnector.safeEntryName(".") == null
        org.moqui.impl.util.ElFinderConnector.safeEntryName("../secret") == "secret"
        org.moqui.impl.util.ElFinderConnector.safeEntryName("foo/bar") == "bar"
        org.moqui.impl.util.ElFinderConnector.safeEntryName("ok-name.txt") == "ok-name.txt"
        org.moqui.impl.util.ElFinderConnector.safeEntryName("path\\to\\file.txt") == "file.txt"
    }

    def "ElFinder rm removes a directory under a writable root"() {
        given:
        File tmp = new File(System.getProperty("java.io.tmpdir"), "elfinder-rm-" + System.currentTimeMillis())
        tmp.mkdirs()
        File sub = new File(tmp, "subdir")
        sub.mkdirs()
        new File(sub, "a.txt").text = "x"
        def conn = new org.moqui.impl.util.ElFinderConnector(ec, "file:" + tmp.getAbsolutePath(), "v0_")
        when:
        conn.delete(conn.joinUnderRoot("subdir"))
        then:
        !sub.exists()
        cleanup:
        tmp.deleteDir()
    }

    def "create UserAccount extra currentPassword is not stored plaintext"() {
        given:
        String uname = "sec.mass." + System.currentTimeMillis()
        when:
        ec.message.clearAll()
        def created = ec.service.sync().name("org.moqui.impl.UserServices.create#UserAccount")
                .parameters([username: uname, newPassword: "SecMass1!!", newPasswordVerify: "SecMass1!!",
                             currentPassword: "plaintext-should-not-stick", passwordSalt: "evilsalt"])
                .disableAuthz().call()
        def ua = null
        SecurityTestSupport.withAuthzDisabled(ec) {
            ua = ec.entity.find("moqui.security.UserAccount").condition("username", uname).one()
        }
        then:
        created?.userId
        ua != null
        ua.currentPassword != "plaintext-should-not-stick"
        ua.passwordSalt != "evilsalt"
        when:
        SecurityTestSupport.logout(ec)
        boolean withNew = SecurityTestSupport.login(ec, uname, "SecMass1!!")
        SecurityTestSupport.logout(ec)
        boolean withExtra = ec.user.loginUser(uname, "plaintext-should-not-stick")
        then:
        withNew
        !withExtra
        cleanup:
        SecurityTestSupport.logout(ec)
        ec.message.clearAll()
        // Unique timestamped username; UserAccount is in a DataFeed so a raw delete is not worth it here.
    }

    def "generic entity REST does not find UserAuthcFactor"() {
        when:
        SecurityTestSupport.login(ec, SecurityTestSupport.ENT_ALL_USERNAME, SecurityTestSupport.ENT_ALL_PASSWORD)
        Throwable thrown = null
        Object result = null
        try {
            result = ec.entity.rest("get", ["moqui.security.UserAuthcFactor"], [:], false)
        } catch (Throwable t) { thrown = t }
        then:
        thrown instanceof ArtifactAuthorizationException
        result == null
        cleanup:
        SecurityTestSupport.logout(ec)
        ec.message.clearAll()
    }

    def "generic entity REST does not create UserLoginKey"() {
        when:
        SecurityTestSupport.login(ec, SecurityTestSupport.ENT_ALL_USERNAME, SecurityTestSupport.ENT_ALL_PASSWORD)
        Throwable thrown = null
        try {
            ec.entity.rest("post", ["moqui.security.UserLoginKey"],
                    [loginKey: "should-not-store", userId: SecurityTestSupport.ENT_ALL_USER_ID,
                     fromDate: ec.user.nowTimestamp], false)
        } catch (Throwable t) { thrown = t }
        def stored = null
        SecurityTestSupport.withAuthzDisabled(ec) {
            stored = ec.entity.find("moqui.security.UserLoginKey").condition("loginKey", "should-not-store").one()
        }
        then:
        thrown instanceof ArtifactAuthorizationException
        stored == null
        cleanup:
        SecurityTestSupport.logout(ec)
        ec.message.clearAll()
    }

    def "put EntitySyncData does not store UserGroupPermission"() {
        given:
        String xml = '<entity-facade-xml><moqui.security.UserGroupPermission userGroupId="' +
                SecurityTestSupport.ES_ALL_GROUP_ID +
                '" userPermissionId="REST_SCHEMA" fromDate="2026-09-01 12:00:00.0"/></entity-facade-xml>'
        when:
        SecurityTestSupport.login(ec, SecurityTestSupport.ES_ALL_USERNAME, SecurityTestSupport.ES_ALL_PASSWORD)
        Throwable thrown = null
        Map result = null
        try {
            result = ec.service.sync().name("org.moqui.impl.EntitySyncServices.put#EntitySyncData")
                    .parameter("entityData", xml).call()
        } catch (Throwable t) { thrown = t }
        def row = null
        SecurityTestSupport.withAuthzDisabled(ec) {
            row = ec.entity.find("moqui.security.UserGroupPermission")
                    .condition("userGroupId", SecurityTestSupport.ES_ALL_GROUP_ID)
                    .condition("userPermissionId", "REST_SCHEMA").one()
        }
        then:
        row == null
        thrown != null || ec.message.hasError() || (result != null && ((result.recordsStored ?: 1) as long) == 0L)
        cleanup:
        SecurityTestSupport.logout(ec)
        ec.message.clearAll()
        SecurityTestSupport.withAuthzDisabled(ec) {
            def leftover = ec.entity.find("moqui.security.UserGroupPermission")
                    .condition("userGroupId", SecurityTestSupport.ES_ALL_GROUP_ID)
                    .condition("userPermissionId", "REST_SCHEMA").one()
            leftover?.delete()
        }
    }

    def "import EntityDataSnapshot rejects parent-segment zipFilename"() {
        when:
        Throwable thrown = null
        try {
            ec.service.sync().name("org.moqui.impl.EntityServices.import#EntityDataSnapshot")
                    .parameter("zipFilename", "../../conf/MoquiProductionConf.xml").disableAuthz().call()
        } catch (Throwable t) { thrown = t }
        then:
        thrown != null || ec.message.hasError()
        cleanup:
        ec.message.clearAll()
    }

    def "data loader restrictSensitiveEntities rejects UserLoginKey"() {
        when:
        String xml = '<entity-facade-xml><moqui.security.UserLoginKey loginKey="loader-should-not" userId="' +
                SecurityTestSupport.NONE_USER_ID + '" fromDate="2026-09-01 12:00:00.0"/></entity-facade-xml>'
        Throwable thrown = null
        try {
            ec.entity.makeDataLoader().xmlText(xml).restrictSensitiveEntities(true).load()
        } catch (Throwable t) { thrown = t }
        def stored = null
        SecurityTestSupport.withAuthzDisabled(ec) {
            stored = ec.entity.find("moqui.security.UserLoginKey").condition("loginKey", "loader-should-not").one()
        }
        then:
        thrown != null
        stored == null
        cleanup:
        ec.message.clearAll()
    }

    def "email tracking pixel marks a known message viewed"() {
        given:
        String id = SecurityTestSupport.EMAIL_PIXEL_ID
        SecurityTestSupport.withAuthzDisabled(ec) {
            def em = ec.entity.find("moqui.basic.email.EmailMessage").condition("emailMessageId", id).one()
            if (em != null && em.statusId != "ES_SENT") {
                ec.service.sync().name("update#moqui.basic.email.EmailMessage")
                        .parameters([emailMessageId: id, statusId: "ES_SENT"]).disableAuthz().requireNewTransaction(true).call()
            }
        }
        when:
        WebFacadeImpl.markEmailMessageViewed(SecurityTestSupport.eci(ec), id + ".png")
        def after = null
        SecurityTestSupport.withAuthzDisabled(ec) {
            after = ec.entity.find("moqui.basic.email.EmailMessage").condition("emailMessageId", id).one()
        }
        then:
        after != null
        after.statusId == "ES_VIEWED"
    }

    def "EntityDataLoader rejects http location in production"() {
        given:
        String oldPurpose = System.getProperty("instance_purpose")
        System.setProperty("instance_purpose", "production")
        when:
        Throwable thrown = null
        try {
            ec.entity.makeDataLoader().location("http://127.0.0.1:9/sec-ssrf")
        } catch (Throwable t) { thrown = t }
        then:
        thrown != null
        (thrown.message ?: "").toLowerCase().contains("production")
        cleanup:
        if (oldPurpose != null) System.setProperty("instance_purpose", oldPurpose)
        else System.clearProperty("instance_purpose")
    }

    def "EntityDataLoader with disableEntityEca can restore privileged group membership"() {
        given:
        String uid = SecurityTestSupport.userIdForUsername(ec, SecurityTestSupport.NONE_USERNAME)
        String fromDate = "2001-02-03 04:05:06.0"
        String xml = '<entity-facade-xml><moqui.security.UserGroupMember userId="' + uid +
                '" userGroupId="ADMIN" fromDate="' + fromDate + '"/></entity-facade-xml>'
        SecurityTestSupport.login(ec, SecurityTestSupport.ENT_ALL_USERNAME, SecurityTestSupport.ENT_ALL_PASSWORD)
        when:
        ec.message.clearAll()
        ec.entity.makeDataLoader().xmlText(xml).disableEntityEca(true).load()
        def row = null
        SecurityTestSupport.withAuthzDisabled(ec) {
            row = ec.entity.find("moqui.security.UserGroupMember")
                    .condition("userId", uid).condition("userGroupId", "ADMIN")
                    .condition("fromDate", ec.l10n.parseTimestamp(fromDate, "yyyy-MM-dd HH:mm:ss.S")).one()
        }
        then:
        row != null
        cleanup:
        SecurityTestSupport.withAuthzDisabled(ec) {
            if (row != null) row.delete()
            else {
                ec.entity.find("moqui.security.UserGroupMember")
                        .condition("userId", uid).condition("userGroupId", "ADMIN").deleteAll()
            }
        }
        SecurityTestSupport.logout(ec)
        ec.message.clearAll()
    }

    def "EntityDataLoader with ECA on does not restore privileged group membership"() {
        given:
        String uid = SecurityTestSupport.userIdForUsername(ec, SecurityTestSupport.NONE_USERNAME)
        String fromDate = "2001-02-03 04:05:07.0"
        String xml = '<entity-facade-xml><moqui.security.UserGroupMember userId="' + uid +
                '" userGroupId="ADMIN" fromDate="' + fromDate + '"/></entity-facade-xml>'
        SecurityTestSupport.login(ec, SecurityTestSupport.ENT_ALL_USERNAME, SecurityTestSupport.ENT_ALL_PASSWORD)
        when:
        ec.message.clearAll()
        Throwable thrown = null
        try {
            ec.entity.makeDataLoader().xmlText(xml).disableEntityEca(false).load()
        } catch (Throwable t) { thrown = t }
        def row = null
        SecurityTestSupport.withAuthzDisabled(ec) {
            row = ec.entity.find("moqui.security.UserGroupMember")
                    .condition("userId", uid).condition("userGroupId", "ADMIN")
                    .condition("fromDate", ec.l10n.parseTimestamp(fromDate, "yyyy-MM-dd HH:mm:ss.S")).one()
        }
        then:
        row == null
        thrown != null
        cleanup:
        SecurityTestSupport.withAuthzDisabled(ec) {
            ec.entity.find("moqui.security.UserGroupMember")
                    .condition("userId", uid).condition("userGroupId", "ADMIN")
                    .condition("fromDate", ec.l10n.parseTimestamp(fromDate, "yyyy-MM-dd HH:mm:ss.S")).deleteAll()
        }
        SecurityTestSupport.logout(ec)
        ec.message.clearAll()
    }

    def "user with entity access saves a form with field, attribute and options"() {
        given:
        SecurityTestSupport.login(ec, SecurityTestSupport.ENT_ALL_USERNAME, SecurityTestSupport.ENT_ALL_PASSWORD)
        ec.message.clearAll()
        when:
        ec.entity.makeValue("moqui.screen.form.DbForm").setAll([formId:"SEC_TEST_FORM", description:"Test form"]).create()
        ec.entity.makeValue("moqui.screen.form.DbFormField").setAll([formId:"SEC_TEST_FORM", fieldName:"favoriteColor",
                title:"Favorite color of \${userFullName}", fieldTypeEnumId:"DBFFT_drop-down", layoutSequenceNum:1]).create()
        ec.entity.makeValue("moqui.screen.form.DbFormFieldAttribute").setAll([formId:"SEC_TEST_FORM", fieldName:"favoriteColor",
                attributeName:"allow-empty", value:"true"]).create()
        ec.entity.makeValue("moqui.screen.form.DbFormFieldOption").setAll([formId:"SEC_TEST_FORM", fieldName:"favoriteColor",
                sequenceNum:1, keyValue:"blue", text:"Blue (like the sky)"]).create()
        def field = ec.entity.find("moqui.screen.form.DbFormField").condition([formId:"SEC_TEST_FORM", fieldName:"favoriteColor"]).one()
        field.set("title", "Favorite color?").update()
        field = ec.entity.find("moqui.screen.form.DbFormField").condition([formId:"SEC_TEST_FORM", fieldName:"favoriteColor"]).one()
        then:
        !ec.user.hasPermission("GROOVY_SHELL_WEB")
        field.title == "Favorite color?"
        ec.entity.find("moqui.screen.form.DbFormFieldAttribute").condition("formId", "SEC_TEST_FORM").one().value == "true"
        ec.entity.find("moqui.screen.form.DbFormFieldOption").condition("formId", "SEC_TEST_FORM").one().text == "Blue (like the sky)"
        cleanup:
        SecurityTestSupport.withAuthzDisabled(ec) {
            for (String entityName in ["DbFormFieldOption", "DbFormFieldAttribute", "DbFormField", "DbForm"])
                ec.entity.find("moqui.screen.form." + entityName).condition("formId", "SEC_TEST_FORM").deleteAll()
        }
        SecurityTestSupport.logout(ec)
        ec.message.clearAll()
    }

    def "update UserAccount changes name and email address"() {
        given:
        String uid = SecurityTestSupport.userIdForUsername(ec, SecurityTestSupport.NONE_USERNAME)
        def before = null
        SecurityTestSupport.withAuthzDisabled(ec) { before = ec.entity.find("moqui.security.UserAccount").condition("userId", uid).one() }
        SecurityTestSupport.login(ec, "john.doe", "moqui")
        ec.message.clearAll()
        when:
        def str = SecurityTestSupport.systemScreenTest(ec).render("Security/UserAccount/UserAccountDetail/updateUserAccount",
                SecurityTestSupport.csrfParams(ec, [userId:uid, userFullName:"Changed Name", emailAddress:"sec.none.changed@example.com"]), "post")
        def after = null
        SecurityTestSupport.withAuthzDisabled(ec) { after = ec.entity.find("moqui.security.UserAccount").condition("userId", uid).one() }
        then:
        !str.errorMessages
        after.userFullName == "Changed Name"
        after.emailAddress == "sec.none.changed@example.com"
        after.username == SecurityTestSupport.NONE_USERNAME
        cleanup:
        SecurityTestSupport.withAuthzDisabled(ec) {
            ec.service.sync().name("update#moqui.security.UserAccount")
                    .parameters([userId:uid, userFullName:before.userFullName, emailAddress:before.emailAddress]).call()
        }
        SecurityTestSupport.logout(ec)
        ec.message.clearAll()
    }

    def "denied entity find writes ArtifactAuthzFailure"() {
        given:
        String uid = SecurityTestSupport.userIdForUsername(ec, SecurityTestSupport.ENT_VIEW_USERNAME)
        long before = 0
        SecurityTestSupport.withAuthzDisabled(ec) {
            before = ec.entity.find("moqui.security.ArtifactAuthzFailure").condition("userId", uid).count()
        }
        when:
        SecurityTestSupport.login(ec, SecurityTestSupport.ENT_VIEW_USERNAME, SecurityTestSupport.ENT_VIEW_PASSWORD)
        Throwable thrown = null
        try {
            ec.entity.find("moqui.security.UserAccount").condition("username", SecurityTestSupport.ENT_VIEW_USERNAME).one()
        } catch (Throwable t) { thrown = t }
        long after = before
        SecurityTestSupport.withAuthzDisabled(ec) {
            after = ec.entity.find("moqui.security.ArtifactAuthzFailure").condition("userId", uid).count()
        }
        then:
        thrown instanceof ArtifactAuthorizationException
        after > before
        cleanup:
        SecurityTestSupport.logout(ec)
        ec.message.clearAll()
    }
}
