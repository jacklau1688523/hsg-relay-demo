package com.hsg.relay.config;

import com.hsg.relay.domain.FieldDefinition;
import com.hsg.relay.repo.FieldDefinitionRepository;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;

/** Make the current candidate provider available to C1/C2 condition trees on new and existing databases. */
@Configuration
public class C1CandidateProviderFieldSeed {
    @Bean
    @Order(2)
    CommandLineRunner seedC1CandidateProviderField(FieldDefinitionRepository fields) {
        return args -> {
            FieldDefinition field = fields.findById("candidateProviderCode")
                    .orElseGet(() -> new FieldDefinition("candidateProviderCode", "候选合作方", "STRING", "EQ,NE", "C1,C2"));
            java.util.LinkedHashSet<String> rules = new java.util.LinkedHashSet<>(java.util.Arrays.asList(field.allowedRules.split(",")));
            rules.add("C1");
            rules.add("C2");
            field.allowedRules = String.join(",", rules);
            field.executionScope = "CANDIDATE";
            fields.save(field);
        };
    }
}
