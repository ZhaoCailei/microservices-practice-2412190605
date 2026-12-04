package com.zjgsu.zcl.lost.client;

import feign.FeignException;
import org.springframework.stereotype.Component;

import java.util.Map;


@Component
public class UserClient {

    /** 被调用的服务名，与 user-service 的 spring.application.name 一致 */
    public static final String USER_SERVICE_NAME = "user-service";
    private final UserServiceClient userServiceClient;
    public UserClient(UserServiceClient userServiceClient) {
        this.userServiceClient = userServiceClient;
    }

    /**
     * 校验用户是否存在。本次请求由 LoadBalancer 实时选实例
     */
    public boolean checkUserExists(Long userId) {
        try {
            Map<String, Object> user = userServiceClient.findById(userId);
            return user != null && user.get("id") != null;
        } catch (FeignException.NotFound e) {
            // 用户不存在：对方明确的业务答案，保留原有 400 语义，不算依赖不可用
            return false;
        } catch (FeignException e) {
            // status > 0：对方返回了非 2xx；status <= 0：Feign 在通信阶段失败（无实例、连接被拒、超时）
            throw new UserServiceUnavailableException("调用 " + USER_SERVICE_NAME + " 失败："
                    + (e.status() > 0
                    ? "对方返回 HTTP " + e.status()
                    : "无法连接到 " + USER_SERVICE_NAME + "（注册中心无可用实例、连接失败或超时）"), e);
        } catch (RuntimeException e) {
            // 负载均衡器没有可用实例、连接/读取超时等
            throw new UserServiceUnavailableException(
                    "调用 " + USER_SERVICE_NAME + " 失败：" + e.getMessage(), e);
        }
    }

    /**
     * “基础设施层面”的失败：连不上、超时、对方 5xx、无可用实例。
     *
     * <p>它只在 {@link UserClient} 里产生，也只被 {@code LostItemController} 捕获，
     * 所以作为静态内部类放在这里，不再单独占一个文件。
     * 注意：与“用户不存在（404）”区分开，404 是正常业务结果，不抛这个异常。
     */
    public static class UserServiceUnavailableException extends RuntimeException {

        public UserServiceUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
