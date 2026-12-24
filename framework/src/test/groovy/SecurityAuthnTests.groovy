/*
 * This software is in the public domain under CC0 1.0 Universal plus a
 * Grant of Patent License.
 */
import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Unroll

class SecurityAuthnTests extends Specification {
    @Shared ExecutionContext ec
    @Shared int maxFailures
    @Shared int disableMinutes

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        SecurityTestSupport.ensureUsers(ec)
        def loginNode = ((org.moqui.impl.context.ExecutionContextImpl) ec).ecfi.getConfXmlRoot()
                .first("user-facade")?.first("login")
        maxFailures = (loginNode?.attribute("max-failures") ?: "3") as int
        disableMinutes = (loginNode?.attribute("disable-minutes") ?: "5") as int
    }
    def cleanupSpec() { SecurityTestSupport.logout(ec); ec.destroy() }
    def setup() { SecurityTestSupport.logout(ec) }

    def "failed logins lock the account after max-failures"() {
        when:
        SecurityTestSupport.resetLockAccount(ec)
        boolean lastWrong = true
        // increment#UserAccountFailedLogins disables when successiveFailedLogins is *greater than* max-failures
        for (int i = 0; i < maxFailures + 1; i++) {
            ec.message.clearErrors()
            lastWrong = ec.user.loginUser(SecurityTestSupport.LOCK_USERNAME, "definitely-wrong-password")
            Thread.sleep(25)
        }
        boolean afterLock = ec.user.loginUser(SecurityTestSupport.LOCK_USERNAME, SecurityTestSupport.LOCK_PASSWORD)
        def locked = null
        SecurityTestSupport.withAuthzDisabled(ec) {
            locked = ec.entity.find("moqui.security.UserAccount")
                    .condition("username", SecurityTestSupport.LOCK_USERNAME).one()
        }
        then:
        !lastWrong
        !afterLock
        locked?.disabled == "Y"
        cleanup:
        SecurityTestSupport.resetLockAccount(ec)
    }

    def "create InitialAdminAccount fails when users already exist"() {
        when:
        def result = ec.service.sync().name("org.moqui.impl.UserServices.create#InitialAdminAccount")
                .parameters([username: "sec.should.not.exist", newPassword: "SecAdmin1!!",
                             newPasswordVerify: "SecAdmin1!!"]).call()
        then:
        ec.message.hasError()
        cleanup:
        ec.message.clearErrors()
    }

    def "short password is rejected"() {
        when:
        SecurityTestSupport.login(ec, SecurityTestSupport.ALL_USERNAME, SecurityTestSupport.ALL_PASSWORD)
        ec.message.clearErrors()
        def result = ec.service.sync().name("org.moqui.impl.UserServices.update#Password")
                .parameters([userId: SecurityTestSupport.userIdForUsername(ec, SecurityTestSupport.ALL_USERNAME),
                             oldPassword: SecurityTestSupport.ALL_PASSWORD,
                             newPassword: "short", newPasswordVerify: "short"]).call()
        then:
        result?.passwordIssues || ec.message.hasError() || (ec.message.messagesString ?: "").toLowerCase().contains("shorter")
        cleanup:
        ec.message.clearAll()
        SecurityTestSupport.login(ec, SecurityTestSupport.ALL_USERNAME, SecurityTestSupport.ALL_PASSWORD)
    }

    def "reset Password unknown user does not succeed"() {
        given:
        String common = "If an account exists for that username or email, a reset password was sent. It may only be used to change your password. Your current password is still valid."
        when:
        ec.message.clearAll()
        def result = ec.service.sync().name("org.moqui.impl.UserServices.reset#Password")
                .parameters([username: "sec.no.such.user.zzz"]).disableAuthz().call()
        then:
        !ec.message.hasError()
        ec.message.publicMessages.contains(common)
        cleanup:
        ec.message.clearAll()
    }

    def "reset Password unknown vs existing messages are not distinguishable"() {
        given:
        String common = "If an account exists for that username or email, a reset password was sent. It may only be used to change your password. Your current password is still valid."
        when:
        ec.message.clearAll()
        ec.service.sync().name("org.moqui.impl.UserServices.reset#Password")
                .parameters([username: "sec.no.such.user.zzz"]).disableAuthz().call()
        String unknownMsg = (ec.message.publicMessages ?: []).join("\n")
        boolean unknownError = ec.message.hasError()
        ec.message.clearAll()
        ec.service.sync().name("org.moqui.impl.UserServices.reset#Password")
                .parameters([username: SecurityTestSupport.ALL_USERNAME]).disableAuthz().call()
        String existingMsg = (ec.message.publicMessages ?: []).join("\n")
        boolean existingError = ec.message.hasError()
        then:
        unknownMsg == existingMsg
        unknownMsg.contains(common)
        !unknownError
        !existingError
        cleanup:
        ec.message.clearAll()
    }

    def "loginUserKey authenticates with a hashed key"() {
        when:
        SecurityTestSupport.login(ec, SecurityTestSupport.ALL_USERNAME, SecurityTestSupport.ALL_PASSWORD)
        String key = ec.user.getLoginKey(1)
        SecurityTestSupport.logout(ec)
        boolean ok = ec.user.loginUserKey(key)
        then:
        key
        ok
        ec.user.username == SecurityTestSupport.ALL_USERNAME
        cleanup:
        SecurityTestSupport.logout(ec)
    }

    def "login unknown vs wrong password messages are not distinguishable"() {
        given:
        String common = "The username or password is not valid"
        when:
        ec.message.clearAll()
        boolean unknownOk = ec.user.loginUser("sec.no.such.user.zzz", "definitely-wrong-password")
        String unknownMsg = (ec.message.errors ?: []).join("\n")
        ec.message.clearAll()
        boolean wrongOk = ec.user.loginUser(SecurityTestSupport.ALL_USERNAME, "definitely-wrong-password")
        String wrongMsg = (ec.message.errors ?: []).join("\n")
        then:
        !unknownOk
        !wrongOk
        unknownMsg == wrongMsg
        unknownMsg.contains(common)
        !unknownMsg.toLowerCase().contains("no account found")
        !wrongMsg.toLowerCase().contains("password incorrect")
        !unknownMsg.contains("sec.no.such.user.zzz")
        !wrongMsg.contains(SecurityTestSupport.ALL_USERNAME)
        cleanup:
        ec.message.clearAll()
    }

    def "send ExternalAuthcCode without pre-auth fails"() {
        when:
        ec.message.clearAll()
        ec.service.sync().name("org.moqui.impl.UserServices.send#ExternalAuthcCode")
                .parameters([factorId: "not-a-real-factor"]).call()
        then:
        ec.message.hasError()
        cleanup:
        ec.message.clearAll()
    }

    def "MFA code verifies and completes login after password pre-auth"() {
        given:
        def stub = new org.moqui.impl.screen.WebFacadeStub(
                ((org.moqui.impl.context.ExecutionContextImpl) ec).ecfi, [:], [:], "post")
        ((org.moqui.impl.context.ExecutionContextImpl) ec).setWebFacade(stub)
        when:
        SecurityTestSupport.logout(ec)
        boolean first = ec.user.loginUser(SecurityTestSupport.MFA_USERNAME, SecurityTestSupport.MFA_PASSWORD)
        String preUser = stub.sessionAttributes.moquiPreAuthcUsername
        ec.message.clearAll()
        def validated = ec.service.sync().name("org.moqui.impl.UserServices.validate#ExternalUserAuthcCode")
                .parameters([code: SecurityTestSupport.MFA_CODE]).call()
        boolean completed = false
        if (validated?.verified) completed = ec.user.internalLoginUser((String) validated.username)
        then:
        !first
        preUser == SecurityTestSupport.MFA_USERNAME
        validated?.verified
        completed
        ec.user.username == SecurityTestSupport.MFA_USERNAME
        cleanup:
        SecurityTestSupport.logout(ec)
        stub.sessionAttributes.clear()
        SecurityTestSupport.withAuthzDisabled(ec) { SecurityTestSupport.ensureMfaFactor(ec) }
        ec.message.clearAll()
    }

    def "wrong MFA code does not verify"() {
        given:
        SecurityTestSupport.withAuthzDisabled(ec) { SecurityTestSupport.ensureMfaFactor(ec) }
        def stub = new org.moqui.impl.screen.WebFacadeStub(
                ((org.moqui.impl.context.ExecutionContextImpl) ec).ecfi, [:], [:], "post")
        ((org.moqui.impl.context.ExecutionContextImpl) ec).setWebFacade(stub)
        when:
        SecurityTestSupport.logout(ec)
        ec.user.loginUser(SecurityTestSupport.MFA_USERNAME, SecurityTestSupport.MFA_PASSWORD)
        ec.message.clearAll()
        def validated = ec.service.sync().name("org.moqui.impl.UserServices.validate#ExternalUserAuthcCode")
                .parameters([code: "000000"]).call()
        then:
        stub.sessionAttributes.moquiPreAuthcUsername == SecurityTestSupport.MFA_USERNAME
        !validated?.verified
        ec.user.username == null || ec.user.username != SecurityTestSupport.MFA_USERNAME
        cleanup:
        SecurityTestSupport.logout(ec)
        stub.sessionAttributes.clear()
        SecurityTestSupport.withAuthzDisabled(ec) { SecurityTestSupport.ensureMfaFactor(ec) }
        ec.message.clearAll()
    }

    static void lockLockUser(ExecutionContext ec, int maxFailures) {
        SecurityTestSupport.resetLockAccount(ec)
        for (int i = 0; i < maxFailures + 1; i++) {
            ec.message.clearErrors()
            ec.user.loginUser(SecurityTestSupport.LOCK_USERNAME, "definitely-wrong-password")
            Thread.sleep(25)
        }
    }

    static void setDisabledDateTime(ExecutionContext ec, java.sql.Timestamp when) {
        String userId = SecurityTestSupport.userIdForUsername(ec, SecurityTestSupport.LOCK_USERNAME)
        SecurityTestSupport.withAuthzDisabled(ec) {
            ec.message.clearErrors()
            ec.service.sync().name("update", "moqui.security.UserAccount")
                    .parameters([userId: userId, disabled: "Y", disabledDateTime: when])
                    .disableAuthz().requireNewTransaction(true).call()
        }
    }

    def "locked account re-enables after the disable window"() {
        when:
        lockLockUser(ec, maxFailures)
        // move disabledDateTime back so disabledDateTime + disable-minutes is in the past
        long pastMs = System.currentTimeMillis() - ((disableMinutes + 1L) * 60L * 1000L)
        setDisabledDateTime(ec, new java.sql.Timestamp(pastMs))
        ec.message.clearErrors()
        boolean reEnabled = ec.user.loginUser(SecurityTestSupport.LOCK_USERNAME, SecurityTestSupport.LOCK_PASSWORD)
        then:
        reEnabled
        ec.user.username == SecurityTestSupport.LOCK_USERNAME
        cleanup:
        SecurityTestSupport.resetLockAccount(ec)
    }

    def "failed logins while disabled refresh disabledDateTime"() {
        when:
        lockLockUser(ec, maxFailures)
        long pastMs = System.currentTimeMillis() - ((disableMinutes + 1L) * 60L * 1000L)
        setDisabledDateTime(ec, new java.sql.Timestamp(pastMs))
        java.sql.Timestamp before = null
        SecurityTestSupport.withAuthzDisabled(ec) {
            before = (java.sql.Timestamp) ec.entity.find("moqui.security.UserAccount")
                    .condition("username", SecurityTestSupport.LOCK_USERNAME).one()?.disabledDateTime
        }
        ec.message.clearErrors()
        ec.user.loginUser(SecurityTestSupport.LOCK_USERNAME, "definitely-wrong-password")
        def afterRow = null
        SecurityTestSupport.withAuthzDisabled(ec) {
            afterRow = ec.entity.find("moqui.security.UserAccount")
                    .condition("username", SecurityTestSupport.LOCK_USERNAME).one()
        }
        ec.message.clearErrors()
        boolean stillLocked = ec.user.loginUser(SecurityTestSupport.LOCK_USERNAME, SecurityTestSupport.LOCK_PASSWORD)
        then:
        afterRow?.disabled == "Y"
        afterRow?.disabledDateTime != null
        before == null || afterRow.disabledDateTime.after(before)
        !stillLocked
        cleanup:
        SecurityTestSupport.resetLockAccount(ec)
    }

    def "update Password public messages do not include the username"() {
        given:
        String shared = "Password could not be updated with the information provided."
        when:
        ec.message.clearAll()
        ec.service.sync().name("org.moqui.impl.UserServices.update#Password")
                .parameters([username: "sec.no.such.user.zzz", oldPassword: "x",
                             newPassword: "SecNew1!!", newPasswordVerify: "SecNew1!!"]).call()
        String unknownMsg = ((ec.message.publicMessages ?: []) + (ec.message.messages ?: [])).join("\n")
        ec.message.clearAll()
        ec.service.sync().name("org.moqui.impl.UserServices.update#Password")
                .parameters([username: SecurityTestSupport.ALL_USERNAME, oldPassword: "definitely-wrong-password",
                             newPassword: "SecNew1!!", newPasswordVerify: "SecNew1!!"]).call()
        String knownMsg = ((ec.message.publicMessages ?: []) + (ec.message.messages ?: [])).join("\n")
        then:
        unknownMsg.contains(shared)
        knownMsg.contains(shared)
        !unknownMsg.contains("sec.no.such.user.zzz")
        !knownMsg.contains(SecurityTestSupport.ALL_USERNAME)
        cleanup:
        ec.message.clearAll()
    }

    def "update Password wrong old password increments successiveFailedLogins"() {
        given:
        String uname = "sec.upw." + System.currentTimeMillis()
        ec.message.clearAll()
        def created = ec.service.sync().name("org.moqui.impl.UserServices.create#UserAccount")
                .parameters([username: uname, newPassword: "SecUpw1!!", newPasswordVerify: "SecUpw1!!",
                             userFullName: uname]).disableAuthz().call()
        Integer before = 0
        SecurityTestSupport.withAuthzDisabled(ec) {
            before = (ec.entity.find("moqui.security.UserAccount").condition("username", uname).one()
                    ?.successiveFailedLogins ?: 0) as Integer
        }
        when:
        ec.message.clearAll()
        ec.service.sync().name("org.moqui.impl.UserServices.update#Password")
                .parameters([username: uname, oldPassword: "wrong-old",
                             newPassword: "SecUpw2!!", newPasswordVerify: "SecUpw2!!"]).call()
        Integer after = before
        SecurityTestSupport.withAuthzDisabled(ec) {
            after = (ec.entity.find("moqui.security.UserAccount").condition("username", uname).one()
                    ?.successiveFailedLogins ?: 0) as Integer
        }
        then:
        created?.userId
        after > before
        cleanup:
        ec.message.clearAll()
    }

    def "reset Password in-parameters do not include a caller template id"() {
        when:
        def sd = ((org.moqui.impl.context.ExecutionContextImpl) ec).ecfi.serviceFacade
                .getServiceDefinition("org.moqui.impl.UserServices.reset#Password")
        then:
        sd != null
        !sd.getInParameterNames().contains("emailTemplateId")
        !sd.getInParameterNames().contains("bodyParameters")
    }

    def "reset Password second call inside the window does not change resetPassword"() {
        given:
        String uname = "sec.rst." + System.currentTimeMillis()
        ec.message.clearAll()
        ec.service.sync().name("org.moqui.impl.UserServices.create#UserAccount")
                .parameters([username: uname, newPassword: "SecRst1!!", newPasswordVerify: "SecRst1!!",
                             userFullName: uname, emailAddress: uname + "@example.com"]).disableAuthz().call()
        when:
        ec.message.clearAll()
        ec.service.sync().name("org.moqui.impl.UserServices.reset#Password")
                .parameters([username: uname]).disableAuthz().call()
        String firstHash = null
        SecurityTestSupport.withAuthzDisabled(ec) {
            firstHash = ec.entity.find("moqui.security.UserAccount").condition("username", uname).one()?.resetPassword
        }
        ec.message.clearAll()
        ec.service.sync().name("org.moqui.impl.UserServices.reset#Password")
                .parameters([username: uname]).disableAuthz().call()
        String secondHash = null
        SecurityTestSupport.withAuthzDisabled(ec) {
            secondHash = ec.entity.find("moqui.security.UserAccount").condition("username", uname).one()?.resetPassword
        }
        then:
        firstHash
        firstHash == secondHash
        cleanup:
        ec.message.clearAll()
    }

    def "update Password rejects resetPassword when resetPasswordSetDate is missing"() {
        given:
        String uname = "sec.rstexp." + System.currentTimeMillis()
        String origPw = "SecRstExp1!!"
        String resetPw = "ResetOld1!!"
        ec.message.clearAll()
        def created = ec.service.sync().name("org.moqui.impl.UserServices.create#UserAccount")
                .parameters([username: uname, newPassword: origPw, newPasswordVerify: origPw,
                             userFullName: uname, emailAddress: uname + "@example.com"]).disableAuthz().call()
        SecurityTestSupport.withAuthzDisabled(ec) {
            def ua = ec.entity.find("moqui.security.UserAccount").condition("username", uname).one()
            String hash = ((org.moqui.impl.context.ExecutionContextImpl) ec).ecfi
                    .getSimpleHash(resetPw, (String) ua.passwordSalt, (String) ua.passwordHashType,
                            "Y".equals(ua.passwordBase64))
            ua.resetPassword = hash
            ua.resetPasswordSetDate = null
            ua.update()
        }
        when:
        ec.message.clearAll()
        ec.service.sync().name("org.moqui.impl.UserServices.update#Password")
                .parameters([username: uname, oldPassword: resetPw,
                             newPassword: "SecNew9!!", newPasswordVerify: "SecNew9!!"]).call()
        String currentHash = null
        String origHash = null
        String msgs = ((ec.message.publicMessages ?: []) + (ec.message.messages ?: [])).join("\n")
        SecurityTestSupport.withAuthzDisabled(ec) {
            def ua = ec.entity.find("moqui.security.UserAccount").condition("username", uname).one()
            currentHash = ua?.currentPassword
            origHash = ((org.moqui.impl.context.ExecutionContextImpl) ec).ecfi
                    .getSimpleHash(origPw, (String) ua.passwordSalt, (String) ua.passwordHashType,
                            "Y".equals(ua.passwordBase64))
        }
        then:
        created?.userId
        msgs.toLowerCase().contains("could not be updated")
        currentHash == origHash
        cleanup:
        SecurityTestSupport.logout(ec)
        ec.message.clearAll()
    }

    def "reset password can be used to update and is then cleared"() {
        given:
        String uname = "sec.rstok." + System.currentTimeMillis()
        String origPw = "SecRstOk1!!"
        String resetPw = "ResetUse1!!"
        String newPw = "SecRstNew1!!"
        ec.message.clearAll()
        def created = ec.service.sync().name("org.moqui.impl.UserServices.create#UserAccount")
                .parameters([username: uname, newPassword: origPw, newPasswordVerify: origPw,
                             userFullName: uname, emailAddress: uname + "@example.com"]).disableAuthz().call()
        SecurityTestSupport.withAuthzDisabled(ec) {
            def ua = ec.entity.find("moqui.security.UserAccount").condition("username", uname).one()
            String hash = ((org.moqui.impl.context.ExecutionContextImpl) ec).ecfi
                    .getSimpleHash(resetPw, (String) ua.passwordSalt, (String) ua.passwordHashType,
                            "Y".equals(ua.passwordBase64))
            ua.resetPassword = hash
            ua.resetPasswordSetDate = ec.user.nowTimestamp
            ua.update()
        }
        when:
        ec.message.clearAll()
        ec.service.sync().name("org.moqui.impl.UserServices.update#Password")
                .parameters([username: uname, oldPassword: resetPw,
                             newPassword: newPw, newPasswordVerify: newPw]).call()
        String resetLeft = "x"
        java.sql.Timestamp setDateLeft = ec.user.nowTimestamp
        SecurityTestSupport.withAuthzDisabled(ec) {
            def ua = ec.entity.find("moqui.security.UserAccount").condition("username", uname).one()
            resetLeft = ua?.resetPassword
            setDateLeft = ua?.resetPasswordSetDate
        }
        SecurityTestSupport.logout(ec)
        boolean withNew = SecurityTestSupport.login(ec, uname, newPw)
        SecurityTestSupport.logout(ec)
        boolean withOld = ec.user.loginUser(uname, origPw)
        then:
        created?.userId
        !resetLeft
        setDateLeft == null
        withNew
        !withOld
        cleanup:
        SecurityTestSupport.logout(ec)
        ec.message.clearAll()
    }

    def "expired reset password is rejected"() {
        given:
        String uname = "sec.rstold." + System.currentTimeMillis()
        String origPw = "SecRstOld1!!"
        String resetPw = "ResetExp1!!"
        ec.message.clearAll()
        def created = ec.service.sync().name("org.moqui.impl.UserServices.create#UserAccount")
                .parameters([username: uname, newPassword: origPw, newPasswordVerify: origPw,
                             userFullName: uname, emailAddress: uname + "@example.com"]).disableAuthz().call()
        SecurityTestSupport.withAuthzDisabled(ec) {
            def ua = ec.entity.find("moqui.security.UserAccount").condition("username", uname).one()
            String hash = ((org.moqui.impl.context.ExecutionContextImpl) ec).ecfi
                    .getSimpleHash(resetPw, (String) ua.passwordSalt, (String) ua.passwordHashType,
                            "Y".equals(ua.passwordBase64))
            ua.resetPassword = hash
            ua.resetPasswordSetDate = new java.sql.Timestamp(System.currentTimeMillis() - 50L * 3600000L)
            ua.update()
        }
        when:
        ec.message.clearAll()
        ec.service.sync().name("org.moqui.impl.UserServices.update#Password")
                .parameters([username: uname, oldPassword: resetPw,
                             newPassword: "SecNew8!!", newPasswordVerify: "SecNew8!!"]).call()
        String msgs = ((ec.message.publicMessages ?: []) + (ec.message.messages ?: [])).join("\n")
        then:
        created?.userId
        msgs.toLowerCase().contains("could not be updated")
        cleanup:
        SecurityTestSupport.logout(ec)
        ec.message.clearAll()
    }

    def "logoutUser sets hasLoggedOut on the account"() {
        when:
        SecurityTestSupport.login(ec, SecurityTestSupport.ALL_USERNAME, SecurityTestSupport.ALL_PASSWORD)
        String userId = ec.user.userId
        ec.user.logoutUser()
        def ua = null
        SecurityTestSupport.withAuthzDisabled(ec) {
            ua = ec.entity.find("moqui.security.UserAccount").condition("userId", userId).one()
        }
        then:
        ua != null
        ua.hasLoggedOut == "Y"
    }

    def "locked account stays locked inside the disable window"() {
        when:
        lockLockUser(ec, maxFailures)
        // disabledDateTime in the recent past: re-enable time is still in the future
        setDisabledDateTime(ec, new java.sql.Timestamp(System.currentTimeMillis() - 1000L))
        ec.message.clearErrors()
        boolean stillLocked = ec.user.loginUser(SecurityTestSupport.LOCK_USERNAME, SecurityTestSupport.LOCK_PASSWORD)
        then:
        !stillLocked
        cleanup:
        SecurityTestSupport.resetLockAccount(ec)
    }

    def "ipAllowed rejects a non-matching IPv4 client"() {
        given:
        def ufi = SecurityTestSupport.eci(ec).userFacade
        ufi.clientIpInternal = "8.8.8.8"
        when:
        boolean ok = ec.user.loginUser(SecurityTestSupport.IP_V4_USERNAME, SecurityTestSupport.IP_V4_PASSWORD)
        then:
        !ok
        cleanup:
        ufi.clientIpInternal = null
        SecurityTestSupport.logout(ec)
        ec.message.clearAll()
    }

    def "ipAllowed accepts a matching IPv4 client"() {
        given:
        def ufi = SecurityTestSupport.eci(ec).userFacade
        ufi.clientIpInternal = SecurityTestSupport.IP_V4_ALLOWED
        when:
        boolean ok = ec.user.loginUser(SecurityTestSupport.IP_V4_USERNAME, SecurityTestSupport.IP_V4_PASSWORD)
        then:
        ok
        ec.user.username == SecurityTestSupport.IP_V4_USERNAME
        cleanup:
        ufi.clientIpInternal = null
        SecurityTestSupport.logout(ec)
        ec.message.clearAll()
    }

    def "ipAllowed rejects IPv6 when the allowed list is IPv4"() {
        given:
        def ufi = SecurityTestSupport.eci(ec).userFacade
        ufi.clientIpInternal = "::1"
        when:
        boolean ok = ec.user.loginUser(SecurityTestSupport.IP_V4_USERNAME, SecurityTestSupport.IP_V4_PASSWORD)
        then:
        !ok
        cleanup:
        ufi.clientIpInternal = null
        SecurityTestSupport.logout(ec)
        ec.message.clearAll()
    }

    def "ipAllowed accepts IPv4 loopback for the loop user"() {
        given:
        def ufi = SecurityTestSupport.eci(ec).userFacade
        ufi.clientIpInternal = "127.0.0.1"
        when:
        boolean ok = ec.user.loginUser(SecurityTestSupport.IP_LOOP_USERNAME, SecurityTestSupport.IP_LOOP_PASSWORD)
        then:
        ok
        cleanup:
        ufi.clientIpInternal = null
        SecurityTestSupport.logout(ec)
        ec.message.clearAll()
    }

    def "ipAllowed accepts IPv6 loopback for the loop user"() {
        given:
        def ufi = SecurityTestSupport.eci(ec).userFacade
        ufi.clientIpInternal = "::1"
        when:
        boolean ok = ec.user.loginUser(SecurityTestSupport.IP_LOOP_USERNAME, SecurityTestSupport.IP_LOOP_PASSWORD)
        then:
        ok
        cleanup:
        ufi.clientIpInternal = null
        SecurityTestSupport.logout(ec)
        ec.message.clearAll()
    }

    static Map userRow(ExecutionContext ec, String username) {
        Map row = null
        SecurityTestSupport.withAuthzDisabled(ec) {
            row = ec.entity.find("moqui.security.UserAccount").condition("username", username).useCache(false).one()?.getMap()
        }
        return row
    }
    static String createTestUser(ExecutionContext ec, String username, String password, Map extra = [:]) {
        ec.message.clearAll()
        return ec.service.sync().name("org.moqui.impl.UserServices.create#UserAccount")
                .parameters([username: username, newPassword: password, newPasswordVerify: password,
                             userFullName: username, emailAddress: username + "@example.com"] + extra)
                .disableAuthz().call()?.userId
    }

    def "a permanently disabled account stays disabled"() {
        given:
        String uname = "sec.dis." + System.currentTimeMillis()
        String userId = createTestUser(ec, uname, "SecDis1!!")
        SecurityTestSupport.login(ec, SecurityTestSupport.ALL_USERNAME, SecurityTestSupport.ALL_PASSWORD)
        ec.service.sync().name("org.moqui.impl.UserServices.disable#UserAccount").parameters([userId: userId]).disableAuthz().call()
        SecurityTestSupport.logout(ec)
        when: "failed logins past the limit"
        for (int i = 0; i < maxFailures + 2; i++) { ec.message.clearAll(); ec.user.loginUser(uname, "definitely-wrong-password") }
        Map afterFailures = userRow(ec, uname)
        and: "a password change by the user"
        ec.message.clearAll()
        Map changeOut = ec.service.sync().name("org.moqui.impl.UserServices.update#Password")
                .parameters([username: uname, oldPassword: "SecDis1!!", newPassword: "SecDis2!!", newPasswordVerify: "SecDis2!!"]).call()
        String changeMsg = ((ec.message.publicMessages ?: []) + (ec.message.messages ?: [])).join("\n")
        Map afterChange = userRow(ec, uname)
        and: "a password set by an admin"
        ec.message.clearAll()
        ec.service.sync().name("org.moqui.impl.UserServices.update#PasswordInternal")
                .parameters([userId: userId, newPassword: "SecDis3!!", newPasswordVerify: "SecDis3!!"]).disableAuthz().call()
        Map afterAdmin = userRow(ec, uname)
        then:
        afterFailures.successiveFailedLogins > maxFailures
        afterFailures.disabled == "Y"
        afterFailures.disabledDateTime == null
        !changeOut?.updateSuccessful
        changeMsg.contains("Password could not be updated with the information provided.")
        afterChange.currentPassword == afterFailures.currentPassword
        afterChange.disabled == "Y"
        afterAdmin.currentPassword != afterChange.currentPassword
        afterAdmin.disabled == "Y"
        cleanup:
        ec.message.clearAll()
    }

    def "a password change ends the disable after failed logins once its window is over"() {
        given:
        String uname = "sec.win." + System.currentTimeMillis()
        String userId = createTestUser(ec, uname, "SecWin1!!")
        Map change = [username: uname, oldPassword: "SecWin1!!", newPassword: "SecWin2!!", newPasswordVerify: "SecWin2!!"]
        when:
        for (int i = 0; i < maxFailures + 1; i++) { ec.message.clearAll(); ec.user.loginUser(uname, "definitely-wrong-password") }
        ec.message.clearAll()
        Map lockedOut = ec.service.sync().name("org.moqui.impl.UserServices.update#Password").parameters(change).call()
        ec.message.clearAll()
        ec.service.sync().name("update#moqui.security.UserAccount").parameters([userId: userId,
                disabledDateTime: new java.sql.Timestamp(System.currentTimeMillis() - ((disableMinutes + 1L) * 60000L))]).disableAuthz().call()
        Map afterOut = ec.service.sync().name("org.moqui.impl.UserServices.update#Password").parameters(change).call()
        Map after = userRow(ec, uname)
        then:
        !lockedOut?.updateSuccessful
        afterOut?.updateSuccessful
        after.disabled == "N"
        after.disabledDateTime == null
        cleanup:
        ec.message.clearAll()
    }

    def "reset Password leaves requirePasswordChange as it is"() {
        given:
        long now = System.currentTimeMillis()
        createTestUser(ec, "sec.rpc.y." + now, "SecRpc1!!", [requirePasswordChange: "Y"])
        createTestUser(ec, "sec.rpc.n." + now, "SecRpc1!!")
        when:
        for (String uname in ["sec.rpc.y." + now, "sec.rpc.n." + now]) {
            ec.message.clearAll()
            ec.service.sync().name("org.moqui.impl.UserServices.reset#Password").parameters([username: uname]).disableAuthz().call()
        }
        Map rowY = userRow(ec, "sec.rpc.y." + now)
        Map rowN = userRow(ec, "sec.rpc.n." + now)
        then:
        rowY.resetPassword && rowN.resetPassword
        rowY.requirePasswordChange == "Y"
        rowN.requirePasswordChange == "N"
        cleanup:
        ec.message.clearAll()
    }

    def "a second factor code takes the place of the old password after the login password was verified"() {
        given:
        String uname = "sec.mfc." + System.currentTimeMillis()
        String userId = createTestUser(ec, uname, "SecMfc1!!")
        def ecfi = ((org.moqui.impl.context.ExecutionContextImpl) ec).ecfi
        SecurityTestSupport.withAuthzDisabled(ec) {
            for (String code in ["11112222", "33334444"])
                ec.entity.makeValue("moqui.security.UserAuthcFactor").setAll([userId: userId, factorTypeEnumId: "UafSingleUse",
                        factorOption: ecfi.getSimpleHash(code, "SaltySalt"), fromDate: ec.user.nowTimestamp])
                        .setSequencedIdPrimary().create()
        }
        def stub = new org.moqui.impl.screen.WebFacadeStub(ecfi, [:], [:], "post")
        ((org.moqui.impl.context.ExecutionContextImpl) ec).setWebFacade(stub)
        Map change = [username: uname, newPassword: "SecMfc2!!", newPasswordVerify: "SecMfc2!!"]
        when: "nobody is pre-authenticated so the old password is needed"
        ec.message.clearAll()
        Map notPreOut = ec.service.sync().name("org.moqui.impl.UserServices.update#Password")
                .parameters(change + [oldPassword: "definitely-wrong-password", code: "11112222"]).call()
        and: "the login password was verified"
        ec.message.clearAll()
        ec.user.loginUser(uname, "SecMfc1!!")
        String preUser = stub.sessionAttributes.moquiPreAuthcUsername
        ec.message.clearAll()
        Map preOut = ec.service.sync().name("org.moqui.impl.UserServices.update#Password")
                .parameters(change + [oldPassword: "ignored", code: "33334444"]).call()
        then:
        !notPreOut?.updateSuccessful
        preUser == uname
        preOut?.updateSuccessful
        cleanup:
        SecurityTestSupport.logout(ec)
        stub.sessionAttributes.clear()
        ec.message.clearAll()
    }

    def "invalid second factor codes for a login count as failed logins"() {
        given:
        String uname = "sec.mfn." + System.currentTimeMillis()
        String userId = createTestUser(ec, uname, "SecMfn1!!")
        SecurityTestSupport.withAuthzDisabled(ec) {
            ec.entity.makeValue("moqui.security.UserAuthcFactor").setAll([userId: userId, factorTypeEnumId: "UafSingleUse",
                    factorOption: ((org.moqui.impl.context.ExecutionContextImpl) ec).ecfi.getSimpleHash("55556666", "SaltySalt"),
                    fromDate: ec.user.nowTimestamp]).setSequencedIdPrimary().create()
        }
        Closure validate = { Map parms -> ec.message.clearAll()
            return ec.service.sync().name("org.moqui.impl.UserServices.validate#UserAuthcFactorCode")
                    .parameters([userId: userId] + parms).disableAuthz().call() }
        SecurityTestSupport.login(ec, SecurityTestSupport.ALL_USERNAME, SecurityTestSupport.ALL_PASSWORD)
        when: "verifying a new factor does not count"
        validate([code: "000000"])
        int afterVerify = (userRow(ec, uname).successiveFailedLogins ?: 0) as int
        and: "a login code does"
        for (int i = 0; i < maxFailures + 1; i++) validate([code: "000000", countFailure: true])
        Map afterCodes = userRow(ec, uname)
        Map whileDisabled = validate([code: "55556666", countFailure: true])
        ec.service.sync().name("org.moqui.impl.UserServices.enable#UserAccount").parameters([userId: userId]).disableAuthz().call()
        Map afterEnable = validate([code: "55556666", countFailure: true])
        then:
        afterVerify == 0
        afterCodes.successiveFailedLogins == maxFailures + 1
        afterCodes.disabled == "Y"
        !whileDisabled?.verified
        afterEnable?.verified
        cleanup:
        ec.message.clearAll()
    }

    @Unroll
    def "account active for a logged in user: #label"() {
        given:
        SecurityTestSupport.login(ec, SecurityTestSupport.ALL_USERNAME, SecurityTestSupport.ALL_PASSWORD)
        long now = System.currentTimeMillis()
        String uname = "sec.act." + now
        String userId = createTestUser(ec, uname, "SecAct1!!")
        Map changes = [userId: userId]
        if (disabledMinutesAgo != null) changes.putAll([disabled: "Y", disabledDateTime: new java.sql.Timestamp(now - disabledMinutesAgo * 60000L)])
        if (permanent) changes.putAll([disabled: "Y", disabledDateTime: null])
        if (terminateMinutes != null) changes.terminateDate = new java.sql.Timestamp(now + terminateMinutes * 60000L)
        ec.service.sync().name("update", "moqui.security.UserAccount").parameters(changes).disableAuthz().call()
        def account = null
        SecurityTestSupport.withAuthzDisabled(ec) {
            account = ec.entity.find("moqui.security.UserAccount").condition("userId", userId).useCache(false).one()
        }
        expect:
        org.moqui.impl.context.UserFacadeImpl.isAccountActive(account) == active
        cleanup:
        SecurityTestSupport.logout(ec)
        ec.message.clearAll()
        where:
        label                                   | permanent | disabledMinutesAgo | terminateMinutes || active
        "enabled"                               | false     | null               | null             || true
        "disabled for a time by failed logins"  | false     | 0                  | null             || true
        "disabled"                              | true      | null               | null             || false
        "terminate date in the future"          | false     | null               | 60               || true
        "terminate date passed"                 | false     | null               | -1               || false
    }

    def "a reset password and a second factor code change the password"() {
        given:
        String uname = "sec.rmf." + System.currentTimeMillis()
        String userId = createTestUser(ec, uname, "SecRmf1!!")
        def ecfi = ((org.moqui.impl.context.ExecutionContextImpl) ec).ecfi
        SecurityTestSupport.withAuthzDisabled(ec) {
            def account = ec.entity.find("moqui.security.UserAccount").condition("userId", userId).useCache(false).one()
            account.setAll([resetPassword: ecfi.getSimpleHash("SecRmfReset", account.passwordSalt, account.passwordHashType, false),
                    resetPasswordSetDate: ec.user.nowTimestamp]).update()
            ec.entity.makeValue("moqui.security.UserAuthcFactor").setAll([userId: userId, factorTypeEnumId: "UafSingleUse",
                    factorOption: ecfi.getSimpleHash("77778888", "SaltySalt"), fromDate: ec.user.nowTimestamp])
                    .setSequencedIdPrimary().create()
        }
        def stub = new org.moqui.impl.screen.WebFacadeStub(ecfi, [:], [:], "post")
        ((org.moqui.impl.context.ExecutionContextImpl) ec).setWebFacade(stub)
        Map change = [username: uname, oldPassword: "SecRmfReset", newPassword: "SecRmf2!!", newPasswordVerify: "SecRmf2!!"]
        when: "the reset password alone asks for a code"
        ec.message.clearAll()
        Map noCodeOut = ec.service.sync().name("org.moqui.impl.UserServices.update#Password").parameters(change).call()
        String preUser = stub.sessionAttributes.moquiPreAuthcUsername
        and: "with the code the password is changed"
        ec.message.clearAll()
        Map codeOut = ec.service.sync().name("org.moqui.impl.UserServices.update#Password")
                .parameters(change + [code: "77778888"]).call()
        then:
        !noCodeOut?.updateSuccessful
        preUser == uname
        codeOut?.updateSuccessful
        codeOut?.username == uname
        cleanup:
        SecurityTestSupport.logout(ec)
        stub.sessionAttributes.clear()
        ec.message.clearAll()
    }

    @Unroll
    def "client IP #clientIp allowed for account with ipAllowed #ipAllowed"() {
        given:
        def eci = (org.moqui.impl.context.ExecutionContextImpl) ec
        String origClientIp = eci.userFacade.clientIpInternal
        String uname = "sec.cip." + System.currentTimeMillis()
        String userId = createTestUser(ec, uname, "SecCip1!!")
        def account = null
        SecurityTestSupport.withAuthzDisabled(ec) {
            account = ec.entity.find("moqui.security.UserAccount").condition("userId", userId).useCache(false).one()
            account.set("ipAllowed", ipAllowed).update()
        }
        when:
        eci.userFacade.clientIpInternal = clientIp
        boolean result = org.moqui.impl.util.MoquiShiroRealm.isClientIpAllowed(eci, account)
        ec.message.clearAll()
        Map changeOut = ec.service.sync().name("org.moqui.impl.UserServices.update#Password")
                .parameters([username: uname, oldPassword: "SecCip1!!", newPassword: "SecCip2!!", newPasswordVerify: "SecCip2!!"]).call()
        then:
        result == allowed
        (changeOut?.updateSuccessful ?: false) == allowed
        cleanup:
        eci.userFacade.clientIpInternal = origClientIp
        ec.message.clearAll()
        where:
        clientIp    | ipAllowed    || allowed
        "10.1.2.3"  | null         || true
        "10.1.2.3"  | "10.1.2.*"   || true
        "10.1.3.3"  | "10.1.2.*"   || false
    }

    def "addresses for authentication codes are shown in full once logged in"() {
        when:
        SecurityTestSupport.logout(ec)
        List before = ["joe@example.com", "801-555-1234", "1234"].collect({ org.moqui.impl.util.UserSecurityChecks.maskAddress(ec, it) })
        SecurityTestSupport.login(ec, SecurityTestSupport.ALL_USERNAME, SecurityTestSupport.ALL_PASSWORD)
        List after = ["joe@example.com", "801-555-1234"].collect({ org.moqui.impl.util.UserSecurityChecks.maskAddress(ec, it) })
        then:
        before == ["j***@example.com", "***1234", "***"]
        after == ["joe@example.com", "801-555-1234"]
        cleanup:
        SecurityTestSupport.logout(ec)
        ec.message.clearAll()
    }
}
