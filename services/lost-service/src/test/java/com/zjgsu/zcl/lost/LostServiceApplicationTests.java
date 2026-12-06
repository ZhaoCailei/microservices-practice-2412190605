package com.zjgsu.zcl.lost;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(properties = {
		// 测试不依赖真实 Nacos：关闭注册与发现
		"spring.cloud.nacos.discovery.enabled=false",
		"spring.cloud.nacos.discovery.register-enabled=false",
		"spring.cloud.service-registry.auto-registration.enabled=false",
		// 测试不依赖真实 MySQL：改用 H2 内存数据库
		"spring.datasource.url=jdbc:h2:mem:lostdb;MODE=MySQL;DB_CLOSE_DELAY=-1",
		"spring.datasource.driver-class-name=org.h2.Driver",
		"spring.datasource.username=sa",
		"spring.datasource.password=",
		"spring.jpa.hibernate.ddl-auto=create-drop",
		"spring.sql.init.mode=never",
		// 测试不创建 RabbitAdmin 连接，也不依赖真实 RabbitMQ
		"spring.rabbitmq.dynamic=false"
})
class LostServiceApplicationTests {

	/** 关闭 Nacos 发现后没有真实的 DiscoveryClient，用 Mock 补齐，保证上下文可加载 */
	@MockitoBean
	private DiscoveryClient discoveryClient;

	@Test
	void contextLoads() {
		// 验证 Spring 上下文能否正常加载
	}
}
