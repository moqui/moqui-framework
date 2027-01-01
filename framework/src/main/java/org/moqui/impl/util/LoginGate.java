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
package org.moqui.impl.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Lets one attempt to log in to an account run at a time: see if the account is disabled, compare the password or code,
 * and count a failure.
 *
 * The failure must be counted in a transaction of its own inside the attempt. Do not start an attempt in a transaction
 * that already changed the UserAccount: another attempt may be waiting for that record.
 */
public class LoginGate {
    private static final Logger logger = LoggerFactory.getLogger(LoginGate.class);
    private static final long WAIT_SECONDS = 10;
    /** The accounts with an attempt now, each its own gate: an account never waits for another one */
    private static final ConcurrentHashMap<String, Gate> gates = new ConcurrentHashMap<>();

    private static class Gate extends ReentrantLock {
        /** attempts inside or waiting, changed inside ConcurrentHashMap.compute only */
        int attempts = 0;
    }

    /** @return the result of the attempt, null when it did not get its turn: answer as for a wrong password or code */
    public static <T> T oneByOne(String userId, Callable<T> attempt) throws Exception {
        Gate gate = gates.compute(userId, (id, current) -> {
            Gate used = current != null ? current : new Gate();
            used.attempts++;
            return used;
        });
        try {
            boolean entered = false;
            try {
                entered = gate.tryLock(WAIT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (!entered) {
                logger.warn("Login attempt for user " + userId + " refused, it waited too long for other attempts");
                return null;
            }
            try {
                return attempt.call();
            } finally {
                gate.unlock();
            }
        } finally {
            gates.compute(userId, (id, current) -> --gate.attempts > 0 ? gate : null);
        }
    }
}
