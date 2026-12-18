package com.example.authserver.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** QFieldCloud 조직 목록 응답에서 admin 조직만 고르는지 확인한다(응답 모양은 2026-12-18 실제 응답 기준). */
class QfieldCloudAuthServiceTest {

    private final QfieldCloudAuthService service = new QfieldCloudAuthService();

    @Test
    void picksOnlyAdminOrganizations() throws Exception {
        String body = "["
                + "{\"username\":\"org-a\",\"membership_role\":\"admin\",\"membership_role_origin\":\"organization_owner\"},"
                + "{\"username\":\"org-b\",\"membership_role\":\"member\",\"membership_role_origin\":\"organization_member\"},"
                + "{\"username\":\"org-c\",\"membership_role\":\"ADMIN\",\"membership_role_origin\":\"organization_member\"},"
                + "{\"username\":\"org-d\",\"membership_role\":\"creator\"}"
                + "]";
        assertEquals(List.of("org-a", "org-c"), service.parseAdminOrganizations(body));
    }

    @Test
    void readsPagedResultsAndEmptyLists() throws Exception {
        assertEquals(List.of("org-p"),
                service.parseAdminOrganizations("{\"results\":[{\"username\":\"org-p\",\"membership_role\":\"admin\"}]}"));
        assertEquals(List.of(), service.parseAdminOrganizations("[]"));
        assertEquals(List.of(), service.parseAdminOrganizations("{\"detail\":\"x\"}"));
    }

    @Test
    void accountIsAdminOnlyWithAdminOrganization() {
        assertTrue(new QfieldAccount("a", List.of("org-a")).organizationAdmin());
        assertFalse(new QfieldAccount("b", List.of()).organizationAdmin());
        assertFalse(new QfieldAccount("c", null).organizationAdmin());
    }
}
