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
package org.moqui.impl.webapp

import groovy.transform.CompileStatic
import jakarta.servlet.http.HttpServletRequest
import org.eclipse.jetty.client.Request
import org.eclipse.jetty.ee11.proxy.ProxyServlet
import org.eclipse.jetty.http.HttpFields

/** Transparent proxy that keeps the credentials and session of the Moqui user here, use with MoquiAuthFilter.
 * Other headers and cookies (including an Authorization header not used to login here) are sent to the proxied server. */
@CompileStatic
class MoquiProxyServlet extends ProxyServlet.Transparent {
    protected final static List<String> credentialHeaders = ["api_key", "login_key", "moquiSessionToken", "SessionToken", "X-CSRF-Token"]
    protected final static List<String> cookieNames = ["rememberMe", "moqui.visitor"]

    @Override
    protected void copyRequestHeaders(HttpServletRequest clientRequest, Request proxyRequest) {
        super.copyRequestHeaders(clientRequest, proxyRequest)

        String sessionCookieName = clientRequest.getServletContext().getSessionCookieConfig().getName() ?: "JSESSIONID"
        boolean usedAuthorization = "true".equals(clientRequest.getAttribute("moqui.request.authorization.used"))
        proxyRequest.headers({ HttpFields.Mutable headers ->
            for (String name in credentialHeaders) headers.remove(name)
            if (usedAuthorization) headers.remove("Authorization")

            List<String> cookies = headers.getValuesList("Cookie")
            headers.remove("Cookie")
            for (String cookie in cookies) {
                String otherCookies = cookie.split(";").collect({ it.trim() })
                        .findAll({ it && !it.startsWith(sessionCookieName + "=") && !cookieNames.contains(it.split("=")[0]) }).join("; ")
                if (otherCookies) headers.add("Cookie", otherCookies)
            }
        })
    }
}
