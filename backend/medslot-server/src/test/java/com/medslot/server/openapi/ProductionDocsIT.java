package com.medslot.server.openapi;

import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={"springdoc.api-docs.enabled=true","springdoc.swagger-ui.enabled=true"})
@ActiveProfiles({"identity","dev-openapi","prod"})
@org.junit.jupiter.api.extension.ExtendWith(com.medslot.server.TestSweeperLifecycleExtension.class)
class ProductionDocsIT {
    static final String SCHEMA="docs_prod_"+UUID.randomUUID().toString().replace("-","");
    @DynamicPropertySource static void props(DynamicPropertyRegistry r){r.add("medslot.db.schema",()->SCHEMA);}
    @Autowired IdentityService service;
    @Autowired TestRestTemplate http;
    @AfterAll static void cleanup(){new JdbcTemplate(DatabaseMigrations.environmentDataSource()).execute("DROP SCHEMA "+SCHEMA+" CASCADE");}
    @Test void prodOverridesDocumentationEvenForAdmin() {
        var tenant=service.bootstrap("docs-prod","Synthetic","admin","Synthetic-password-91");
        var token=service.login(tenant.key(),"admin","Synthetic-password-91").token();var headers=new HttpHeaders();headers.setBearerAuth(token);
        for(var path:new String[]{"/v3/api-docs","/swagger-ui/index.html"})assertEquals(403,http.exchange(path,HttpMethod.GET,new HttpEntity<>(headers),String.class).getStatusCode().value());
        assertEquals(401,http.getForEntity("/api/tenants/me",String.class).getStatusCode().value());
    }
}
