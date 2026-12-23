/*
 * This software is in the public domain under CC0 1.0 Universal plus a
 * Grant of Patent License.
 *
 * To the extent possible under law, the author(s) have dedicated all
 * copyright and related and neighboring rights to this software to the
 * public domain worldwide. This software is distributed without any
 * warranty.
 *
 * You should have received a copy of the CC0 Public Domain Dedication
 * along with this software (see the LICENSE.md file). If not, see
 * <http://creativecommons.org/publicdomain/zero/1.0/>.
 */

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityList
import org.moqui.impl.context.ExecutionContextImpl
import org.moqui.impl.screen.ScreenUrlInfo
import org.moqui.jcache.MCache
import org.moqui.screen.ScreenTest
import org.moqui.screen.ScreenTest.ScreenTestRender
import spock.lang.Shared
import spock.lang.Specification

/** Saved finds, the columns a user selects, scheduled renders of a saved find, and the URL parameters they depend on */
class SavedFindTests extends Specification {
    static final String LIST_PATH = "Security/UserAccount/UserAccountList"
    static final String LIST_SCREEN = "component://tools/screen/System/Security/UserAccount/UserAccountList.xml"
    static final String LIST_FORM = LIST_SCREEN + ".form_list\$UserAccountList"

    @Shared ExecutionContext ec
    @Shared ScreenTest system

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        SecurityTestSupport.ensureUsers(ec)
        system = SecurityTestSupport.systemScreenTest(ec)
    }
    def cleanupSpec() { SecurityTestSupport.logout(ec); ec.destroy() }
    def setup() { ec.message.clearAll(); loginAll() }
    def cleanup() { ec.message.clearAll() }

    void loginAll() { SecurityTestSupport.login(ec, SecurityTestSupport.ALL_USERNAME, SecurityTestSupport.ALL_PASSWORD) }
    void loginView() { SecurityTestSupport.login(ec, SecurityTestSupport.VIEW_USERNAME, SecurityTestSupport.VIEW_PASSWORD) }
    ScreenTestRender post(String transition, Map parms) {
        return system.render(LIST_PATH + "/" + transition, SecurityTestSupport.csrfParams(ec, parms), "post")
    }
    static String text(ScreenTestRender str) { return ((str.errorMessages ?: []) + [str.output ?: ""]).join("\n") }
    EntityList rows(String entityName, Map condition) {
        EntityList list = null
        SecurityTestSupport.withAuthzDisabled(ec) { list = ec.entity.find(entityName).condition(condition).useCache(false).list() }
        return list
    }
    /** Save a find as the current user and return its ID */
    String saveFind(String description) {
        post("formSaveFind", [formLocation: LIST_FORM, _findDescription: description, username: "sec.", username_op: "begins"])
        return rows("moqui.screen.form.FormListFind", [description: description])?.getFirst()?.formListFindId
    }
    static String unique(String name) { return name + " " + System.nanoTime() }

    def "a find is saved, made the default, scheduled and deleted"() {
        when:
        String userId = ec.user.userId
        String findId = saveFind(unique("Life cycle"))
        EntityList fields = rows("moqui.screen.form.FormListFindField", [formListFindId: findId])
        post("formSaveFind", [formLocation: LIST_FORM, formListFindId: findId, MakeDefault: "Y"])
        int defaults = rows("moqui.screen.form.FormListFindUserDefault", [formListFindId: findId, userId: userId]).size()
        post("formSaveFind", [formListFindId: findId, ScheduleFind: "Y", screenPath: "/apps/system/" + LIST_PATH,
                              renderMode: "csv", cronSelected: "0 0 6 ? * MON"])
        EntityList schedules = rows("moqui.screen.ScreenScheduled", [formListFindId: findId])
        SecurityTestSupport.withAuthzDisabled(ec) {
            ec.entity.makeValue("moqui.screen.ScreenScheduledLock")
                    .setAll([screenScheduledId: schedules.getFirst()?.screenScheduledId, lastRunTime: ec.user.nowTimestamp]).create()
        }
        post("formSaveFind", [formLocation: LIST_FORM, formListFindId: findId, DeleteFind: "Y"])
        then:
        findId
        fields.any { it.fieldName == "username" && it.fieldValue == "sec." }
        defaults == 1
        schedules.size() == 1
        schedules.getFirst().userId == userId
        rows("moqui.screen.form.FormListFind", [formListFindId: findId]).size() == 0
        rows("moqui.screen.form.FormListFindUserDefault", [formListFindId: findId]).size() == 0
        rows("moqui.screen.ScreenScheduled", [formListFindId: findId]).size() == 0
        rows("moqui.screen.ScreenScheduledLock", [screenScheduledId: schedules.getFirst().screenScheduledId]).size() == 0
    }

    def "saving a find or columns needs the session token"() {
        given:
        String description = unique("No token")
        when:
        ScreenTestRender find = system.render(LIST_PATH + "/formSaveFind",
                [formLocation: LIST_FORM, _findDescription: description, username: "sec.", username_op: "begins"], "post")
        ScreenTestRender columns = system.render(LIST_PATH + "/formSelectColumns",
                [formLocation: LIST_FORM, ResetColumns: "Y"], "post")
        then:
        text(find).toLowerCase().contains("token")
        text(columns).toLowerCase().contains("token")
        rows("moqui.screen.form.FormListFind", [description: description]).size() == 0
    }

    def "saving a find or columns needs a user"() {
        given:
        SecurityTestSupport.logout(ec)
        ExecutionContextImpl eci = (ExecutionContextImpl) ec
        def sd = eci.ecfi.screenFacade.getScreenDefinition(LIST_SCREEN)
        when:
        String findId = org.moqui.impl.screen.ScreenForm.processFormSavedFind(eci, sd)
        String findErrors = ec.message.errorsString
        ec.message.clearAll()
        org.moqui.impl.screen.ScreenForm.saveFormConfig(eci)
        String columnErrors = ec.message.errorsString
        then:
        findId == null
        findErrors.contains("No user logged in")
        columnErrors.contains("No user logged in")
    }

    def "a find is only for a form of the application"() {
        when:
        ScreenTestRender str = post("formSaveFind", [formLocation: location, _findDescription: "Other form", username: "sec."])
        then:
        text(str).contains("Form location invalid")
        rows("moqui.screen.form.FormListFind", [formLocation: location]).size() == 0
        where:
        location << ["dbresource://none/Other.xml.form_list\$Other", LIST_SCREEN + ".form_list\$NoSuchForm"]
    }

    def "a find is scheduled or made a default only by a user it belongs to"() {
        when:
        String findId = saveFind(unique("Mine"))
        loginView()
        ScreenTestRender schedule = post("formSaveFind", [formListFindId: findId, ScheduleFind: "Y",
                screenPath: "/apps/system/" + LIST_PATH, renderMode: "csv", cronSelected: "0 0 6 ? * MON"])
        ScreenTestRender makeDefault = post("formSaveFind", [formLocation: LIST_FORM, formListFindId: findId, MakeDefault: "Y"])
        then:
        findId
        text(schedule).contains("not associated")
        text(makeDefault).contains("not associated")
        rows("moqui.screen.ScreenScheduled", [formListFindId: findId]).size() == 0
        rows("moqui.screen.form.FormListFindUserDefault", [formListFindId: findId]).size() == 0
    }

    def "selected columns are kept for each user"() {
        given: "a second user with the same access"
        String otherName = "sec.col." + System.currentTimeMillis()
        String otherId = SecurityAuthnTests.createTestUser(ec, otherName, "SecCol1!!")
        SecurityTestSupport.withAuthzDisabled(ec) {
            ec.entity.makeValue("moqui.security.UserGroupMember").setAll([userGroupId: SecurityTestSupport.ALL_GROUP_ID,
                    userId: otherId, fromDate: ec.user.nowTimestamp]).create()
        }
        Closure columns = { String field -> '[{"id":"column_0","order":0,"children":[{"id":"' + field + '","order":0}]}]' }
        Closure configId = { rows("moqui.screen.form.FormConfigUser", [formLocation: LIST_FORM, userId: ec.user.userId]).getFirst()?.formConfigId }
        Closure fieldNames = { String id -> rows("moqui.screen.form.FormConfigField", [formConfigId: id])*.fieldName }
        when:
        post("formSelectColumns", [formLocation: LIST_FORM, SaveColumns: "Y", columnsTree: columns("username")])
        String allId = configId()
        SecurityTestSupport.login(ec, otherName, "SecCol1!!")
        post("formSelectColumns", [formLocation: LIST_FORM, formConfigId: allId, SaveColumns: "Y", columnsTree: columns("emailAddress")])
        String otherConfigId = configId()
        post("formSelectColumns", [formLocation: LIST_FORM, SaveColumns: "Y", columnsTree: columns("userId")])
        String otherAgainId = configId()
        then:
        allId && otherConfigId
        allId != otherConfigId
        otherAgainId == otherConfigId
        fieldNames(allId) == ["username"]
        fieldNames(otherConfigId) == ["userId"]
        cleanup:
        post("formSelectColumns", [formLocation: LIST_FORM, ResetColumns: "Y"])
        loginAll()
        post("formSelectColumns", [formLocation: LIST_FORM, ResetColumns: "Y"])
    }

    /** Render a schedule as the job does, with no user logged in and authz disabled (see ServiceCallAsyncImpl); returns the subject and whether the file was written */
    Map runSchedule(String userId, String findId, String subject) {
        String name = "saved-find-test-" + System.nanoTime()
        File file = new File(((ExecutionContextImpl) ec).ecfi.runtimePath + "/tmp/" + name + ".csv")
        file.parentFile.mkdirs()
        String scheduledId = null
        SecurityTestSupport.logout(ec)
        SecurityTestSupport.withAuthzDisabled(ec) {
            scheduledId = ec.entity.makeValue("moqui.screen.ScreenScheduled").setAll([screenPath: "/apps/system/" + LIST_PATH,
                    formListFindId: findId, renderMode: "csv", noResultsAbort: "N", cronExpression: "0 * * * * ?",
                    emailSubject: subject, userId: userId,
                    // the location is expanded with the subject in the context, so remember it from there
                    saveToLocation: '${ec.context.getSharedMap().put("savedFindTestSubject", emailSubject) ? "" : ""}' + file.path])
                    .setSequencedIdPrimary().create().screenScheduledId
        }
        ec.context.getSharedMap().remove("savedFindTestSubject")
        ec.service.sync().name("org.moqui.impl.ScreenServices.render#ScheduledScreen")
                .parameters([screenScheduledId: scheduledId]).disableAuthz().call()
        Map result = [written: file.exists(), content: file.exists() ? file.text : null, errors: ec.message.errorsString,
                      subject: ec.context.getSharedMap().get("savedFindTestSubject"),
                      lastRunTime: rows("moqui.screen.ScreenScheduledLock", [screenScheduledId: scheduledId]).getFirst()?.lastRunTime]
        file.delete()
        SecurityTestSupport.withAuthzDisabled(ec) {
            ec.entity.find("moqui.screen.ScreenScheduledLock").condition("screenScheduledId", scheduledId).deleteAll()
            ec.entity.find("moqui.screen.ScreenScheduled").condition("screenScheduledId", scheduledId).deleteAll()
        }
        return result
    }

    def "a scheduled find is rendered with the authorization of its user"() {
        when:
        String findId = saveFind(unique("Scheduled"))
        Map allowed = runSchedule(SecurityTestSupport.userIdForUsername(ec, SecurityTestSupport.ALL_USERNAME), findId, "Report")
        Map notAllowed = runSchedule(SecurityTestSupport.userIdForUsername(ec, SecurityTestSupport.NONE_USERNAME), findId, "Report")
        then:
        allowed.written
        allowed.content.contains(SecurityTestSupport.ALL_USERNAME)
        allowed.lastRunTime
        !notAllowed.written
        notAllowed.lastRunTime
        !notAllowed.errors
    }

    def "a saved find description stays text in the scheduled email subject"() {
        when:
        String description = unique('Cost ${6 * 7} "quoted"')
        String findId = saveFind(description)
        post("formSaveFind", [formListFindId: findId, ScheduleFind: "Y", screenPath: "/apps/system/" + LIST_PATH,
                              renderMode: "csv", cronSelected: "0 0 6 ? * MON"])
        String subject = rows("moqui.screen.ScreenScheduled", [formListFindId: findId]).getFirst()?.emailSubject
        Map run = runSchedule(SecurityTestSupport.userIdForUsername(ec, SecurityTestSupport.ALL_USERNAME), findId, subject)
        then:
        run.subject.startsWith(description + " ")
        run.subject.length() > description.length() + 1
        !run.subject.substring(description.length()).contains('$')
    }

    def "the subject of a schedule for a user stays text without a saved find"() {
        when:
        Map run = runSchedule(SecurityTestSupport.userIdForUsername(ec, SecurityTestSupport.ALL_USERNAME), null, 'Weekly ${6 * 7}')
        then:
        run.written
        run.subject == 'Weekly ${6 * 7}'
    }

    def "URL parameter values may be empty or have equals signs"() {
        when:
        def sfi = ((ExecutionContextImpl) ec).ecfi.screenFacade
        def sd = sfi.getScreenDefinition(LIST_SCREEN)
        Map query = [:]
        ScreenUrlInfo.parseSubScreenPath(sd, sd, [], "Other?a=1&b=&c=x=y&d=YWI=&e=p%3Dq", query, sfi)
        Map path = [:]
        ScreenUrlInfo.parseSubScreenPath(sd, sd, [], "Other/~a=1/~b=/~c=x=y/~d=YWI=", path, sfi)
        then:
        query == [a: "1", b: "", c: "x=y", d: "YWI=", e: "p=q"]
        path == [a: "1", b: "", c: "x=y", d: "YWI="]
    }

    def "a screen path is resolved once, and the parameters after a transition are those of each request"() {
        when:
        def sfi = ((ExecutionContextImpl) ec).ecfi.screenFacade
        def sd = sfi.getScreenDefinition(LIST_SCREEN)
        def resolve = { List<String> path -> ScreenUrlInfo.getScreenUrlInfo(sfi, sd, sd, new ArrayList<String>(path), null, 0) }
        ScreenUrlInfo first = resolve([])
        ScreenUrlInfo again = resolve([])
        ScreenUrlInfo one = resolve(["formSaveFind", "one"])
        ScreenUrlInfo two = resolve(["formSaveFind", "two", "more"])
        then:
        first.targetExists
        again.is(first)
        one.targetExists && one.targetTransitionActualName == "formSaveFind"
        one.extraPathNameList == ["one"]
        two.targetExists && two.extraPathNameList == ["two", "more"]
        !resolve(["no-such-path"]).targetExists
    }

    def "the caches with request paths in their keys have a size limit"() {
        expect:
        ec.cache.getCache(name).unwrap(MCache.class).maxEntries == limit
        where:
        name | limit
        "screen.url" | 20000
        "screen.find.path" | 5000
    }
}
