package com.shenzhenenergy.newplatform.core;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;
import io.netty.channel.ChannelOption;
import java.time.Duration;

/** Spring Boot 4 的客户端显式配置，共享连接超时和响应大小边界。 */
@Configuration
public class NetworkConfiguration {
    /** 提供可clone的WebClient构建器，领域客户端保留各自身份与错误转换。 */
    @Bean public WebClient.Builder platformWebClientBuilder(){
        HttpClient client=HttpClient.create().option(ChannelOption.CONNECT_TIMEOUT_MILLIS,10000).responseTimeout(Duration.ofSeconds(180));
        return WebClient.builder().clientConnector(new ReactorClientHttpConnector(client)).codecs(c->c.defaultCodecs().maxInMemorySize(32*1024*1024));
    }
}
