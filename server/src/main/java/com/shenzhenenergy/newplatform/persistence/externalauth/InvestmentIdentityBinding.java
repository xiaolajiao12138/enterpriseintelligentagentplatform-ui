package com.shenzhenenergy.newplatform.persistence.externalauth;

/**
 * 管理员提交的投资账号及同名归属核对使用的用户中心 ID。
 */
public record InvestmentIdentityBinding(String investmentLoginName, String userHubUserId) {
    public record Candidate(String investmentLoginName, String platformUserId, String outcome) {
    }
}
