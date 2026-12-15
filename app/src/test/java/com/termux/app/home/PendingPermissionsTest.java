package com.termux.app.home;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
public class PendingPermissionsTest {

    @Test
    public void admitOnlyOncePerRequestId() {
        PendingPermissions permissions = new PendingPermissions();
        assertTrue(permissions.admit("req_1"));
        assertFalse("re-presentation must not duplicate the card",
            permissions.admit("req_1"));
        assertTrue(permissions.isPending("req_1"));
        assertFalse(permissions.admit(null));
        assertFalse(permissions.admit(""));
    }

    @Test
    public void claimSucceedsExactlyOnceAndBlocksReAdmit() {
        PendingPermissions permissions = new PendingPermissions();
        assertFalse("unknown id cannot be claimed", permissions.claim("req_1"));
        assertTrue(permissions.admit("req_1"));
        assertTrue(permissions.claim("req_1"));
        assertFalse("second answer tap must be a no-op", permissions.claim("req_1"));
        assertFalse("answered id must not re-present from a snapshot",
            permissions.admit("req_1"));
        assertFalse(permissions.isPending("req_1"));
    }

    @Test
    public void clearResetsPendingAndAnswered() {
        PendingPermissions permissions = new PendingPermissions();
        assertTrue(permissions.admit("req_1"));
        assertTrue(permissions.claim("req_1"));
        permissions.clear();
        assertTrue(permissions.admit("req_1"));
        assertTrue(permissions.isPending("req_1"));
    }
}
