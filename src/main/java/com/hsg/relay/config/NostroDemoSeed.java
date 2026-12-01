package com.hsg.relay.config;

import com.hsg.relay.nostro.*;
import com.hsg.relay.repo.ProviderRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Demo only: preserve historical balances by copying them into explicitly marked demo snapshots. */
@Configuration
public class NostroDemoSeed {
    @Bean @org.springframework.core.annotation.Order(10) CommandLineRunner seedDemoNostro(ProviderRepository providers,NostroSyncConfigRepository configs,
                                           NostroSyncService sync,
                                           @Value("${hsg.nostro.allow-demo-source:false}") boolean allowDemo) {
        return args -> {
            if (!allowDemo) return;
            for (var provider:providers.findAll()) {
                if (configs.existsById(provider.code)) continue;
                NostroSyncConfig config=new NostroSyncConfig(provider.code);
                config.syncEnabled=true;
                config.syncMode="API";
                config.adapterCode="DEMO_ROUTING_CONFIG";
                config.maxSnapshotAgeSeconds=180;
                configs.save(config);
                sync.sync(provider.code);
            }
        };
    }
}
