/*
 * This software is in the public domain under CC0 1.0 Universal plus a
 * Grant of Patent License.
 */
package org.moqui.impl.util

import groovy.transform.CompileStatic
import org.moqui.context.ArtifactAuthorizationException
import org.moqui.context.ArtifactExecutionInfo
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.moqui.impl.context.ExecutionContextImpl
import org.moqui.impl.context.renderer.MarkdownTemplateRenderer
import org.moqui.impl.context.renderer.NoTemplateRenderer
import org.moqui.context.TemplateRenderer
import org.moqui.util.SystemBinding
import org.moqui.util.WebUtilities

@CompileStatic
class UserSecurityChecks {
    static final String DEFAULT_PRIVILEGED_GROUPS = "ADMIN,ADMIN_ADV"
    static final String DEFAULT_APPLICATION_ADMIN_GROUPS = "MarbleErpAdmin,POP_COMMERCE_ADMIN,HIVE_MIND_ADMIN"
    static final String DEFAULT_SEALED_PERMISSIONS =
            "GROOVY_SHELL_WEB,SQL_RUNNER_WEB,SERVICE_LOAD_RUNNER,ADMIN_LOGIN_AS,ADMIN_PASSWORD,ElasticRemote,KibanaRemote,REST_SCHEMA"

    /** Permission for settings with expressions, the same one as for the Groovy Shell */
    static final String EXPRESSION_PERMISSION = "GROOVY_SHELL_WEB"
    /** Form field attributes with plain text, all others may have an expression */
    static final Set<String> PLAIN_FIELD_ATTRIBUTES = new HashSet<>(["title", "tooltip", "text", "alt", "prefix", "badge",
            "confirmation", "current-description", "default-text", "default-value", "default-value-from", "default-value-thru",
            "ac-initial-text", "disable-message", "background-message", "format", "text-format", "mask", "accept", "input-type",
            "current", "icon", "style", "container-style", "width", "height"])

    /** Permission to update the UserAccount of another user, the same one as for the password of another user */
    static final String ACCOUNT_PERMISSION = "ADMIN_PASSWORD"
    /** UserAccount fields that are not for the user of the account to update */
    static final Set<String> ADMIN_ACCOUNT_FIELDS = Collections.unmodifiableSet(
            new HashSet<String>(WebUtilities.USER_ACCOUNT_IDENTITY_FIELDS - ["username", "emailAddress", "passwordHint"]))

    /** UserAccount fields used for login */
    static final List<String> LOGIN_ACCOUNT_FIELDS = Collections.unmodifiableList(["username", "emailAddress", "partyId",
            "externalUserId", "currentPassword", "publicKey", "ipAllowed", "requirePasswordChange", "disabled", "terminateDate"])

    static Set<String> privilegedGroups() {
        String raw = SystemBinding.getPropOrEnv("user_privileged_groups")
        if (raw == null || raw.isEmpty()) raw = DEFAULT_PRIVILEGED_GROUPS
        return WebUtilities.csvIdSet(raw)
    }

    /** Administrator groups of applications, managed by their members and users with the ADMIN_PASSWORD permission */
    static Set<String> applicationAdminGroups() {
        String raw = SystemBinding.getPropOrEnv("user_application_admin_groups")
        if (raw == null) raw = DEFAULT_APPLICATION_ADMIN_GROUPS
        return WebUtilities.csvIdSet(raw)
    }

    static Set<String> sealedPermissions() {
        String raw = SystemBinding.getPropOrEnv("user_sealed_permissions")
        if (raw == null || raw.isEmpty()) raw = DEFAULT_SEALED_PERMISSIONS
        return WebUtilities.csvIdSet(raw)
    }

    static void assertPrivilegedGroupMembership(ExecutionContext ec, String userGroupId) {
        if (userGroupId == null || userGroupId.isEmpty()) return
        ExecutionContextImpl eci = (ExecutionContextImpl) ec
        if (eci.artifactExecutionFacade.authzDisabled) return
        if (!privilegedGroups().contains(userGroupId)) {
            if (isDirectCall(ec)) assertGroupMembership(ec, userGroupId)
            return
        }
        if (eci.userFacade.isInGroup(userGroupId)) return
        throw new ArtifactAuthorizationException(
                "User is not authorized to change membership of group ${userGroupId}")
    }
    /** A user may add users to and remove them from: a group the user is in, a group of the same type as an application
     * administrator group the user is in, and with the ADMIN_PASSWORD permission any group that is not privileged. */
    static void assertGroupMembership(ExecutionContext ec, String userGroupId) {
        if (userGroupId == null || userGroupId.isEmpty()) return
        ExecutionContextImpl eci = (ExecutionContextImpl) ec
        // with no current user this is part of login with an external account, etc
        if (eci.artifactExecutionFacade.authzDisabled || !eci.userFacade.getUserId()) return
        if (eci.userFacade.isInGroup(userGroupId)) return
        if (!privilegedGroups().contains(userGroupId)) {
            if (eci.userFacade.hasPermission(ACCOUNT_PERMISSION)) return
            Set<String> adminGroups = applicationAdminGroups()
            String groupType = getGroupType(eci, userGroupId)
            if (groupType && !adminGroups.contains(userGroupId) && adminGroups.any({ String adminGroupId ->
                    eci.userFacade.isInGroup(adminGroupId) && groupType == getGroupType(eci, adminGroupId) })) return
        }
        throw new ArtifactAuthorizationException(
                "User is not authorized to change membership of group ${userGroupId}")
    }
    private static String getGroupType(ExecutionContextImpl eci, String userGroupId) {
        return eci.entityFacade.find("moqui.security.UserGroup").condition("userGroupId", userGroupId)
                .useCache(true).disableAuthz().one()?.getNoCheckSimple("groupTypeEnumId")
    }

    /** Login fields of an account in a privileged group are for the user of the account and members of the group to change */
    static void assertPrivilegedAccountUpdate(ExecutionContext ec, EntityValue value, EntityValue original, boolean isDelete) {
        if (original == null) return
        if (!isDelete) {
            // for the time after failed logins
            boolean isTimedDisable = value.getNoCheckSimple("disabled") == "Y" && value.isFieldSet("disabledDateTime") &&
                    value.getNoCheckSimple("disabledDateTime") != null
            boolean isChange = LOGIN_ACCOUNT_FIELDS.any({ String fieldName ->
                value.isFieldSet(fieldName) && value.getNoCheckSimple(fieldName) != original.getNoCheckSimple(fieldName) &&
                        !(isTimedDisable && fieldName == "disabled") })
            if (!isChange) return
        }
        assertPrivilegedAccount(ec, original.getNoCheckSimple("userId") as String)
        assertApplicationAdminAccount(ec, original.getNoCheckSimple("userId") as String)
    }
    static void assertApplicationAdminAccount(ExecutionContext ec, String userId) {
        ExecutionContextImpl eci = (ExecutionContextImpl) ec
        if (!userId || eci.artifactExecutionFacade.authzDisabled) return
        String curUserId = eci.userFacade.getUserId()
        if (!curUserId || curUserId == userId || eci.userFacade.hasPermission(ACCOUNT_PERMISSION)) return
        Set<String> accountGroups = eci.userFacade.getUserGroupIdSet(userId)
        for (String userGroupId in applicationAdminGroups()) {
            if (accountGroups.contains(userGroupId) && !eci.userFacade.isInGroup(userGroupId))
                throw new ArtifactAuthorizationException(
                        "User is not authorized to change the account of a member of group ${userGroupId}")
        }
    }
    static void assertPrivilegedAccount(ExecutionContext ec, String userId) {
        if (userId == null || userId.isEmpty()) return
        ExecutionContextImpl eci = (ExecutionContextImpl) ec
        if (eci.artifactExecutionFacade.authzDisabled) return
        // with no current user this is part of login, password reset, etc
        String curUserId = eci.userFacade.getUserId()
        if (curUserId == null || curUserId.isEmpty() || curUserId == userId) return
        Set<String> accountGroups = eci.userFacade.getUserGroupIdSet(userId)
        for (String userGroupId in privilegedGroups()) {
            if (accountGroups.contains(userGroupId) && !eci.userFacade.isInGroup(userGroupId))
                throw new ArtifactAuthorizationException(
                        "User is not authorized to change the account of a member of group ${userGroupId}")
        }
    }

    static void assertSealedPermissionGrant(ExecutionContext ec, String userPermissionId) {
        if (userPermissionId == null || userPermissionId.isEmpty()) return
        ExecutionContextImpl eci = (ExecutionContextImpl) ec
        if (eci.artifactExecutionFacade.authzDisabled) return
        if (!sealedPermissions().contains(userPermissionId)) return
        if (eci.userFacade.hasPermission(userPermissionId)) return
        throw new ArtifactAuthorizationException(
                "User is not authorized to grant permission ${userPermissionId}")
    }

    /** Is the current service called for a web request directly (from a screen, REST, etc) and not by another service? */
    static boolean isDirectCall(ExecutionContext ec) {
        ExecutionContextImpl eci = (ExecutionContextImpl) ec
        if (ec.web == null || eci.artifactExecutionFacade.authzDisabled) return false
        int serviceCount = 0
        for (ArtifactExecutionInfo aei in eci.artifactExecutionFacade.getStackArray())
            if (aei.typeEnum == ArtifactExecutionInfo.AT_SERVICE) serviceCount++
        return serviceCount <= 1
    }
    /** Is the current service call limited to the user's own account? */
    static boolean isOwnAccountOnly(ExecutionContext ec) {
        return isDirectCall(ec) && !ec.user.hasPermission(ACCOUNT_PERMISSION)
    }
    static void removeAdminAccountFields(ExecutionContext ec, Map<String, Object> parameters) {
        for (String fieldName in ADMIN_ACCOUNT_FIELDS) {
            Object value = parameters.get(fieldName)
            if (value != null && value != "" && fieldName != "partyId")
                ec.logger.info("Field ${fieldName} not used in update by user ${ec.user.userId} of own account")
            parameters.remove(fieldName)
        }
    }

    /** Check permission to change fields that may have an expression, plain text and ${fieldName} need no permission.
     * @param original The current record for an update, fields with the same value are not checked
     * @param templateFields Names of fields with text
     * @param expressionFields Names of fields with an expression, a single name or true/false needs no permission */
    static void assertExpressionFields(ExecutionContext ec, EntityValue value, EntityValue original,
                                       List<String> templateFields, List<String> expressionFields) {
        for (String fieldName in templateFields)
            if (hasExpression(value.getNoCheckSimple(fieldName) as String)) assertExpressionField(ec, value, original, fieldName)
        for (String fieldName in expressionFields) {
            String text = value.getNoCheckSimple(fieldName) as String
            if (text != null && !text.trim().matches("\\w*")) assertExpressionField(ec, value, original, fieldName)
        }
    }
    static void assertExpressionField(ExecutionContext ec, EntityValue value, EntityValue original, String fieldName) {
        assertFieldChange(ec, value, original, fieldName, "an expression in field ${fieldName} of ${value.resolveEntityName()}")
    }
    /** Check permission to change a field, useDescription is for the message: User is not authorized to use ... */
    static void assertFieldChange(ExecutionContext ec, EntityValue value, EntityValue original, String fieldName, String useDescription) {
        ExecutionContextImpl eci = (ExecutionContextImpl) ec
        if (eci.artifactExecutionFacade.authzDisabled) return
        if (original != null && value.getNoCheckSimple(fieldName) == original.getNoCheckSimple(fieldName)) return
        if (eci.userFacade.hasPermission(EXPRESSION_PERMISSION)) return
        throw new ArtifactAuthorizationException("User is not authorized to use ${useDescription}, requires permission ${EXPRESSION_PERMISSION}")
    }
    /** Check permission to change the location of a template, screen, etc to something other than a component:// location */
    static void assertComponentLocation(ExecutionContext ec, EntityValue value, EntityValue original, String fieldName) {
        String location = value.getNoCheckSimple(fieldName) as String
        if (location == null || location.isEmpty()) return
        if (location.matches("component://[\\w/.\\-]+") && !WebUtilities.hasParentSegment(location)) return
        assertFieldChange(ec, value, original, fieldName, "location ${location}")
    }
    /** Check permission to change the location of content to something other than a location under one of the content
     * roots or a file in the screen directory of a component */
    static void assertContentLocation(ExecutionContext ec, EntityValue value, EntityValue original, String fieldName, List<String> contentRoots) {
        String location = value.getNoCheckSimple(fieldName) as String
        if (location == null || location.isEmpty()) return
        if (!WebUtilities.hasParentSegment(location) && (location.matches("component://[\\w.\\-]+/screen/.+") ||
                contentRoots.any({ String root -> root && location.startsWith(root.endsWith("/") ? root : root + "/") }))) return
        assertFieldChange(ec, value, original, fieldName, "content location ${location}")
    }
    /** Is the resource at the location, by its extension, rendered with a template engine? Not so for markdown and plain HTML. */
    static boolean isTemplateLocation(ExecutionContext ec, String location) {
        if (location == null || location.isEmpty()) return false
        TemplateRenderer tr = ((ExecutionContextImpl) ec).resourceFacade.getTemplateRendererByLocation(location.replaceAll("/+\$", ""))
        return tr != null && !(tr instanceof MarkdownTemplateRenderer) && !(tr instanceof NoTemplateRenderer)
    }
    /** An email address or phone number as shown to the user: as is once logged in, before that only enough to recognize it */
    static String maskAddress(ExecutionContext ec, String address) {
        if (address == null || address.isEmpty() || ec.user.userId) return address
        int atIdx = address.indexOf("@")
        if (atIdx > 0) return address.substring(0, 1) + "***" + address.substring(atIdx)
        return address.length() > 6 ? "***" + address.substring(address.length() - 4) : "***"
    }
    /** Does the text have anything to expand other than simple placeholders like ${fieldName}? */
    static boolean hasExpression(String text) {
        if (text == null || text.indexOf('$') == -1) return false
        if (text.contains('\\') || text.contains('"""')) return true
        return text.replaceAll('\\$\\{\\w+\\}', ' ').find('\\$[{A-Za-z_]') != null
    }
}
