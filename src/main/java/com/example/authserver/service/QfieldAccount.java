package com.example.authserver.service;

import java.util.List;

/**
 * QFieldCloud 로그인으로 확인한 계정.
 *
 * @param username            sj-lab 에서 쓰는 사용자명(로그인 때 입력한 값 그대로 — 회원 기록의 키라 바꾸지 않는다)
 * @param adminOrganizations  이 계정이 QFieldCloud 조직(Organization)에서 {@code admin} 역할을 가진 조직 이름.
 *                            조직 소유자도 QFieldCloud 가 {@code admin} 으로 알려 준다.
 */
public record QfieldAccount(String username, List<String> adminOrganizations) {

    public QfieldAccount {
        adminOrganizations = adminOrganizations == null ? List.of() : List.copyOf(adminOrganizations);
    }

    /** 한 조직에서라도 admin 이면 sj-lab 관리자 페이지에 들어갈 수 있다. */
    public boolean organizationAdmin() {
        return !adminOrganizations.isEmpty();
    }
}
