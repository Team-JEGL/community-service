package com.github.teamjegl.community

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.ConfigurationPropertiesScan
import org.springframework.boot.runApplication
import org.springframework.scheduling.annotation.EnableScheduling

@SpringBootApplication(proxyBeanMethods = false)
@ConfigurationPropertiesScan
@EnableScheduling
class CommunityApplication

@Suppress("SpreadOperator")
fun main(args: Array<String>) {
    runApplication<CommunityApplication>(*args)
}
