package com.medslot.server.catalog;

import io.swagger.v3.oas.models.media.Schema;
import java.util.List;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

/** D-owned schema semantics; does not modify A's public documentation/security configuration. */
@Configuration
@Profile("identity & dev-openapi & !prod")
public class CatalogOpenApiDocumentation {
    @Bean
    @Order(Ordered.LOWEST_PRECEDENCE - 1)
    OpenApiCustomizer catalogAssignableDocumentation() {
        return api -> {
            for (var name : List.of("StaffResource", "StaffQualifications")) {
                var schema = api.getComponents() == null || api.getComponents().getSchemas() == null
                    ? null : api.getComponents().getSchemas().get(name);
                if (schema == null || schema.getProperties() == null) continue;
                var assignable = schema.getProperties().get("assignable");
                if (assignable instanceof Schema<?> property) {
                    property.setDescription("派生自工作人员档案 active；false 表示档案已停用，资源历史保留但不可用于新分配，写接口返回409。");
                }
            }
        };
    }
}
