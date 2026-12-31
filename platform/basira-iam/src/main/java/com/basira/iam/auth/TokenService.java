package com.basira.iam.auth;

import com.basira.iam.account.Account;
import com.basira.iam.config.IamProperties;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.core.crypto.TokenSigner;
import com.basira.sdk.core.id.Ids;
import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/** 签发访问令牌和服务令牌。令牌中只放角色，权限点由各服务按角色解析。声明含义见设计文档 1.7。 */
@Service
public class TokenService {

    public record AccessToken(String token, Instant expiresAt) {
    }

    /** 代管访问写入令牌的信息。 */
    public record DelegationClaim(String grantId, String targetOrgId, boolean readOnly, List<String> resources,
                                  List<String> objectIds, Instant expiresAt) {
    }

    private final TokenSigner signer;
    private final IamProperties props;
    private final String issuer;
    private final Clock clock;

    public TokenService(TokenSigner signer, IamProperties props,
                        com.basira.sdk.starter.BasiraProperties basira, Clock clock) {
        this.signer = signer;
        this.props = props;
        this.issuer = basira.getIam().getIssuer();
        this.clock = clock;
    }

    /** access token 有效期（代管会话据此确定结束时间）。 */
    public java.time.Duration accessTtl() {
        return props.accessTokenTtl();
    }

    public AccessToken userToken(Account a, List<String> roles, String sessionId, DelegationClaim dlg) {
        Instant now = clock.instant();
        Instant exp = now.plus(props.accessTokenTtl());
        Map<String, Object> c = base(a.id(), now);
        c.put("sid", sessionId);
        c.put("acct_type", a.accountType());
        c.put("roles", roles);
        c.put("authz_ver", a.authzVersion());
        if (dlg == null) {
            c.put("org_id", a.orgId());
            c.put("org_type", BasiraContext.orgTypeOf(a.orgId()).name());
        } else {
            // 代管期间以目标组织身份访问；令牌不能晚于授权结束时间
            exp = exp.isAfter(dlg.expiresAt()) ? dlg.expiresAt() : exp;
            c.put("org_id", dlg.targetOrgId());
            c.put("org_type", "TENANT");
            c.put("dlg", Map.of("grant_id", dlg.grantId(), "home_org", a.orgId(), "read_only", dlg.readOnly(),
                    "scope", Map.of("resources", dlg.resources(), "object_ids", dlg.objectIds())));
        }
        c.put("exp", Date.from(exp));
        return new AccessToken(signer.sign(c), exp);
    }

    public AccessToken serviceToken(String serviceName, List<String> permissions) {
        Instant now = clock.instant();
        Instant exp = now.plus(props.serviceTokenTtl());
        Map<String, Object> c = base("svc:" + serviceName, now);
        c.put("acct_type", "SERVICE");
        c.put("svc_perms", permissions);
        c.put("org_id", "PLATFORM");
        c.put("org_type", "PLATFORM");
        c.put("exp", Date.from(exp));
        return new AccessToken(signer.sign(c), exp);
    }

    private Map<String, Object> base(String sub, Instant now) {
        Map<String, Object> c = new HashMap<>();
        c.put("iss", issuer);
        c.put("sub", sub);
        c.put("jti", Ids.next("JTI"));
        c.put("iat", Date.from(now));
        c.put("nbf", Date.from(now));
        return c;
    }
}
