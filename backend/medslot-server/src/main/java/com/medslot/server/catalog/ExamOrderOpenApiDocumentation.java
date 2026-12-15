package com.medslot.server.catalog;

import io.swagger.v3.oas.models.media.*;
import java.util.*;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.*;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

@Configuration @Profile("identity & dev-openapi & !prod")
public class ExamOrderOpenApiDocumentation {
    private static ObjectSchema object(Map<String,Schema> properties){
        var schema=new ObjectSchema();properties.forEach(schema::addProperty);schema.setRequired(new ArrayList<>(properties.keySet()));schema.setAdditionalProperties(false);return schema;
    }
    private static Schema uuid(){return new StringSchema().format("uuid");}
    private static Schema integer(int min){return new IntegerSchema().minimum(java.math.BigDecimal.valueOf(min));}
    private static ArraySchema array(Schema element){return new ArraySchema().items(element);}
    @Bean @Order(Ordered.LOWEST_PRECEDENCE)
    @SuppressWarnings({"rawtypes","unchecked"})
    OpenApiCustomizer legalExamOrderDocumentation(){return api->{
        var schemas=api.getComponents().getSchemas();
        for(var name:List.of("ExamRulePublication","LegalExamOrderCreate","LegalExamOrderRuleRefresh","LegalOrderItemInput")){
            var value=schemas.get(name);if(value!=null)value.setAdditionalProperties(false);
        }
        for(var name:List.of("LegalExamOrderCreate","LegalExamOrderRuleRefresh")){
            var value=(Schema)schemas.get(name).getProperties().get("items");value.setMinItems(1);value.setMaxItems(100);
        }
        var prerequisites=(Schema)schemas.get("LegalOrderItemInput").getProperties().get("prerequisiteItemIds");
        prerequisites.setMaxItems(100);prerequisites.setUniqueItems(true);
        var payload=object(Map.of(
            "formatVersion",integer(1).maximum(java.math.BigDecimal.ONE),
            "exam",object(Map.of("id",uuid(),"tenant_id",uuid(),"code",new StringSchema(),"name",new StringSchema(),
                "category_code",new StringSchema(),"description",new StringSchema(),"version",new IntegerSchema().format("int64").minimum(java.math.BigDecimal.ONE),"service_duration_seconds",integer(1))),
            "roomQuantity",integer(0).maximum(java.math.BigDecimal.valueOf(100)),
            "equipment",array(object(Map.of("capability_code",new StringSchema(),"quantity",integer(1)))),
            "staff",array(object(Map.of("kind",new StringSchema()._enum(List.of("DOCTOR","TECHNICIAN")),"quantity",integer(1)))),
            "offsets",array(object(Map.of("resource_kind",new StringSchema()._enum(List.of("EQUIPMENT","STAFF","ROOM","PATIENT")),"before_seconds",integer(0),"after_seconds",integer(0)))),
            "dependencies",array(object(Map.of("prerequisite_exam_item_id",uuid(),"min_gap_seconds",integer(0)))),
            "combinations",array(object(Map.of("id",uuid(),"equipmentIds",array(uuid()),"staffResourceIds",array(uuid()),"roomIds",array(uuid())))),
            "substitutions",array(object(Map.of("combination_id",uuid(),"resource_kind",new StringSchema()._enum(List.of("EQUIPMENT","STAFF")),"source_id",uuid(),"target_id",uuid(),
                "source_equipment_id",uuid().nullable(true),"target_equipment_id",uuid().nullable(true),"source_staff_id",uuid().nullable(true),"target_staff_id",uuid().nullable(true))))
        ));
        schemas.put("PublishedExamRulePayloadV1",payload);
        var policyProperties=new LinkedHashMap<String,Schema>();
        var names=Map.ofEntries(Map.entry("zoneId","zone_id"),Map.entry("firstDate","first_date"),Map.entry("lastDate","last_date"),
            Map.entry("minLeadSeconds","min_lead_seconds"),Map.entry("maxLeadSeconds","max_lead_seconds"),Map.entry("cancellationAllowed","cancellation_allowed"),
            Map.entry("cancellationNoticeSeconds","cancellation_notice_seconds"),Map.entry("rescheduleAllowed","reschedule_allowed"),Map.entry("rescheduleNoticeSeconds","reschedule_notice_seconds"),
            Map.entry("waitlistAllowed","waitlist_allowed"),Map.entry("existingBookingWaitlistAllowed","existing_booking_waitlist_allowed"),Map.entry("invitationTtlSeconds","invitation_ttl_seconds"),
            Map.entry("waitlistNoticeSeconds","waitlist_notice_seconds"),Map.entry("waitlistOrder","waitlist_order"));
        names.forEach((camel,snake)->policyProperties.put(snake,(Schema)schemas.get("BookingRules").getProperties().get(camel)));
        var frozenPolicy=object(policyProperties);frozenPolicy.setNullable(true);schemas.put("PublishedExamBookingPolicyV2",frozenPolicy);
        var v2Properties=new LinkedHashMap<String,Schema>(payload.getProperties());
        v2Properties.put("formatVersion",integer(2).maximum(java.math.BigDecimal.valueOf(2)));
        v2Properties.put("bookingPolicy",new Schema().$ref("#/components/schemas/PublishedExamBookingPolicyV2"));
        v2Properties.put("consumableNeeds",array(object(Map.of("consumable_id",uuid(),"quantity",integer(1).maximum(java.math.BigDecimal.valueOf(1000000000))))));
        schemas.put("PublishedExamRulePayloadV2",object(v2Properties));
        schemas.get("PublishedExamRule").addProperty("payload",new ComposedSchema().oneOf(List.of(
            new Schema().$ref("#/components/schemas/PublishedExamRulePayloadV1"),new Schema().$ref("#/components/schemas/PublishedExamRulePayloadV2"))));
        for(var name:List.of("PublishedExamRule","LegalExamOrder","LegalOrderItem","OrderDependency")){
            var value=schemas.get(name);if(value!=null)value.setRequired(new ArrayList<>(value.getProperties().keySet()));
        }
    };}
}
