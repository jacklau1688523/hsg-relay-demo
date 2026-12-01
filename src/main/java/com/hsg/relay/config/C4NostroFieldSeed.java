package com.hsg.relay.config;

import com.hsg.relay.domain.FieldDefinition;
import com.hsg.relay.nostro.NostroFieldResolver;
import com.hsg.relay.repo.FieldDefinitionRepository;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class C4NostroFieldSeed {
    @Bean CommandLineRunner seedC4NostroFields(FieldDefinitionRepository fields) {
        return args -> {
            field(fields,"providerLiquidityEnabled","合作方资金校验开关","BOOLEAN","EQ,NE");
            field(fields,"candidateNostroCurrency","当前扣账币种","STRING","EQ,NE");
            field(fields,"candidateNostroAccountId","当前 Nostro 账户","STRING","EQ,NE");
            field(fields,"nostroAccountBalance","Nostro 账户余额","DECIMAL","EQ,NE,GT,GTE,LT,LTE");
            field(fields,"nostroPendingReserved","有效未记账占用","DECIMAL","EQ,NE,GT,GTE,LT,LTE");
            field(fields,"nostroAvailableBalance","可用头寸","DECIMAL","EQ,NE,GT,GTE,LT,LTE");
            field(fields,"requiredNostroAmount","本笔所需头寸","DECIMAL","EQ,NE,GT,GTE,LT,LTE");
            field(fields,"nostroSnapshotAgeSeconds","银行余额数据年龄（秒）","INTEGER","EQ,NE,GT,GTE,LT,LTE");
            field(fields,"nostroSnapshotStatus","银行余额新鲜度","STRING","EQ,NE");
        };
    }
    private static void field(FieldDefinitionRepository repository,String code,String name,String type,String ops) {
        if (repository.existsById(code)) return;
        FieldDefinition field=new FieldDefinition(code,name,type,ops,"C4");
        field.valueSource="DATA_RESOLVER"; field.resolverCode=NostroFieldResolver.CODE;
        field.executionScope="CANDIDATE"; field.cachePolicy="REQUEST";
        repository.save(field);
    }
}
