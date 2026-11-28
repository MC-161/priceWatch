package dev.pricewatch.alert;

import dev.pricewatch.PriceWatchProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

@Configuration(proxyBeanMethods = false)
class NotifierConfig {

    @Bean
    Notifier notifier(RestClient.Builder builder, PriceWatchProperties props) {
        var ntfy = props.alert().ntfy();
        return ntfy.topic() == null || ntfy.topic().isBlank()
                ? new LogNotifier()
                : new NtfyNotifier(builder, ntfy.baseUrl(), ntfy.topic());
    }
}
