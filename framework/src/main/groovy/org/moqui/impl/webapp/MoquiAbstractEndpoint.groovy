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
import org.moqui.impl.context.ExecutionContextFactoryImpl
import org.moqui.impl.context.ExecutionContextImpl
import org.moqui.impl.context.UserFacadeImpl
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import jakarta.servlet.http.HttpSession

import jakarta.websocket.*
import jakarta.websocket.server.HandshakeRequest

/**
 * An abstract class for WebSocket Endpoint that does basic setup, including creating an ExecutionContext with the user
 * logged if they were logged in for the corresponding HttpSession (based on the WebSocket HandshakeRequest, ie the
 * HTTP upgrade request, tied to an existing HttpSession).
 *
 * The main method to implement is the onMessage(String) method.
 *
 * If you override the onOpen() method call the super method first.
 * If you override the onClose() method call the super method last (will clear out all internal fields).
 */
@CompileStatic
abstract class MoquiAbstractEndpoint extends Endpoint implements MessageHandler.Whole<String> {
    private final static Logger logger = LoggerFactory.getLogger(MoquiAbstractEndpoint.class)

    protected ExecutionContextFactoryImpl ecfi = (ExecutionContextFactoryImpl) null
    protected Session session = (Session) null
    protected HttpSession httpSession = (HttpSession) null
    protected HandshakeRequest handshakeRequest = (HandshakeRequest) null
    protected String userId = (String) null
    protected String username = (String) null
    protected boolean destroyInitialEci = true
    /** ECI created for this open. GroovyShellEndpoint keeps it; others destroy it in onOpen. */
    protected ExecutionContextImpl initialEci = (ExecutionContextImpl) null

    MoquiAbstractEndpoint() { super() }

    ExecutionContextFactoryImpl getEcf() { return ecfi }
    HttpSession getHttpSession() { return httpSession }
    Session getSession() { return session }
    String getUserId() { return userId }
    String getUsername() { return username }

    @Override
    void onOpen(Session session, EndpointConfig config) {
        this.session = session
        ecfi = (ExecutionContextFactoryImpl) config.userProperties.get("executionContextFactory")
        handshakeRequest = (HandshakeRequest) config.userProperties.get("handshakeRequest")
        // Jetty 12 EE 11 bug https://github.com/jetty/jetty.project/issues/11809
        // httpSession = handshakeRequest != null ? (HttpSession) handshakeRequest.getHttpSession() : (HttpSession) config.userProperties.get("httpSession")
        httpSession = (HttpSession) config.userProperties.get("httpSession")

        // Same as MoquiServlet.service: do not inherit a leftover ECI/user on this dispatch thread.
        ExecutionContextImpl leftover = ecfi.activeContext.get()
        if (leftover != null) {
            logger.warn("In WebSocket onOpen there is already an ExecutionContext for user ${leftover.user.username} (from ${leftover.forThreadId}:${leftover.forThreadName}) in this thread (${Thread.currentThread().id}:${Thread.currentThread().name}), destroying")
            try {
                leftover.destroy()
            } catch (Throwable t) {
                logger.error("Error destroying ExecutionContext already in place in WebSocket onOpen", t)
            }
        }

        ExecutionContextImpl eci = ecfi.getEci()
        this.initialEci = eci
        try {
            if (httpSession != null) {
                eci.userFacade.initFromHttpSession(httpSession)
            } else if (handshakeRequest != null) {
                eci.userFacade.initFromHandshakeRequest(handshakeRequest)
            } else {
                logger.warn("No HandshakeRequest or HttpSession found opening WebSocket Session ${session.id}, not logging in user")
            }

            userId = eci.user.userId
            username = eci.user.username

            Long timeout = (Long) config.userProperties.get("maxIdleTimeout")
            if (timeout != null && session.getMaxIdleTimeout() > 0 && session.getMaxIdleTimeout() < timeout)
                session.setMaxIdleTimeout(timeout)

            session.addMessageHandler(this)

            if (logger.isTraceEnabled()) logger.trace("Opened WebSocket Session ${session.getId()}, userId: ${userId} (${username}), timeout: ${session.getMaxIdleTimeout()}ms")
        } finally {
            if (eci != null && destroyInitialEci) {
                eci.destroy()
                this.initialEci = null
            } else if (eci != null) {
                // Endpoint owns the ECI for the connection; unbind from this dispatch thread.
                ecfi.activeContext.remove()
                ecfi.activeContextMap.remove(Thread.currentThread().threadId())
            }
        }
        /*
        logger.info("Opened WebSocket Session ${session.getId()}, parameters: ${session.getRequestParameterMap()}, username: ${session.getUserPrincipal()?.getName()}, config props: ${config.userProperties}")
        for (String attrName in httpSession.getAttributeNames())
            logger.info("WebSocket Session ${session.getId()}, session attribute: ${attrName}=${httpSession.getAttribute(attrName)}")
        */
    }

    /** Is the account of the user who opened the WebSocket still active? Check this for use after onOpen. */
    boolean isUserActive(ExecutionContextImpl eci) {
        if (userId == null) return false
        return UserFacadeImpl.isAccountActive(eci.entityFacade.find("moqui.security.UserAccount").condition("userId", userId)
                .useCache(true).disableAuthz().one())
    }
    void closeInactive() {
        session?.close(new CloseReason(CloseReason.CloseCodes.VIOLATED_POLICY, "User account or permission no longer active"))
    }

    @Override
    abstract void onMessage(String message)

    @Override
    void onClose(Session session, CloseReason closeReason) {
        this.session = null
        this.httpSession = null
        this.handshakeRequest = null
        this.ecfi = null
        if (logger.isTraceEnabled()) logger.trace("Closed WebSocket Session ${session.getId()}: ${closeReason.reasonPhrase}")
    }

    @Override
    void onError(Session session, Throwable thr) {
        if (thr instanceof SocketTimeoutException || (thr.getMessage() != null && thr.getMessage().toLowerCase().contains("timeout"))) {
            logger.info("Timeout in WebSocket Session ${session.getId()}, User ${userId} (${username}): ${thr.getMessage()}")
        } else if (userId == null) {
            // a visitor who is refused: no stack trace, anybody can cause it
            logger.info("WebSocket Session ${session.getId()} without a login ended: ${thr.getClass().simpleName}")
        } else {
            logger.warn("Error in WebSocket Session ${session.getId()}, User ${userId} (${username})", thr)
        }
    }
}
