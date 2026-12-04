package com.zjgsu.zcl.lost;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.openfeign.EnableFeignClients;

@SpringBootApplication
// 扫描 @FeignClient 接口
@EnableFeignClients
public class LostServiceApplication {

	public static void main(String[] args) {
		SpringApplication.run(LostServiceApplication.class, args);
	}

}
