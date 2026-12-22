package com.capstone.xor.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

// @Scheduled 메서드(TrashPurgeScheduler)를 켠다
@Configuration
@EnableScheduling
public class SchedulingConfig {
}
