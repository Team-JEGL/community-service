package com.github.teamjegl.community

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Configuration

class CommunitySettingsTest {
    private val context =
        ApplicationContextRunner().withUserConfiguration(Settings::class.java).withPropertyValues(
            "community.global-space-id=01a22161-fe80-7000-8000-00000000f000",
            "community.system-principal-id=01a22161-fe80-7000-8000-000000005e01",
            "community.crew.max-open-per-user=1",
            "community.space.member-limit.max=2",
            "community.space.member-limit.default=2",
        )

    @Test
    fun `starts with every operating value and all phase 2 flags off`() {
        context.run { assertThat(it).hasNotFailed() }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "community.opening.channel=true",
            "community.opening.entitlement-item=true",
            "community.opening.ai-event=true",
            "community.nested-spaces=true",
            "community.external-binding=true",
            "community.crew.max-open-per-user=0",
            "community.invitation.ttl=PT0S",
            "community.space.member-limit.default=3",
            "community.space.member-limit.default=0",
            "community.global-space-id=5d1f0f0e-8d4b-4c55-9e0a-0d7c3f0b8a11",
        ],
    )
    fun `refuses unimplemented features and impossible values`(property: String) {
        context.withPropertyValues(property).run { assertThat(it).hasFailed() }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(CommunitySettings::class)
    class Settings
}
