package dev.pricewatch.target;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.pricewatch.PriceWatchProperties;
import dev.pricewatch.poll.PollRepository;
import dev.pricewatch.poll.UrlGuard;
import dev.pricewatch.price.Money;
import dev.pricewatch.schedule.JobRepository;
import dev.pricewatch.schedule.Pause;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** Request validation only. Bad input must be a 400, never a 500. */
@WebMvcTest(TargetController.class)
@Import(TargetControllerTest.Settings.class)
class TargetControllerTest {

    /** The real settings from application.yml: the local access filter runs in this slice too. */
    @TestConfiguration(proxyBeanMethods = false)
    @EnableConfigurationProperties(PriceWatchProperties.class)
    static class Settings {
    }

    @Autowired
    MockMvc mvc;

    @MockitoBean
    TargetService targetService;

    @MockitoBean
    TargetViews views;

    @MockitoBean
    UrlGuard guard;

    @MockitoBean
    PollRepository polls;

    @MockitoBean
    JobRepository jobs;

    @MockitoBean
    Pause pause;

    @ParameterizedTest
    @CsvSource({
            "ZZZ, 49.99,                .price", // well-formed code that isn't a currency
            "GBP, 49.99999,             .price", // more decimals than the schema holds
            "GBP, 1234567890123456.00,  .price", // more whole digits than the schema holds
            "GBP, 0,                    .price",
            "GBP, 49.99,                [[",     // not a valid CSS selector
            "GBP, 49.99,                json-ld:a//b", // not a valid product-data path
    })
    void rejectsBadTargets(String currency, String threshold, String selector) throws Exception {
        create(currency, threshold, selector).andExpect(status().isBadRequest());
    }

    @Test
    void validTargetPassesValidation() throws Exception {
        when(targetService.create(any(), any(), any(), any(), anyInt(), any()))
                .thenReturn(new Target(1, "https://shop.example/a", "shop.example", null, ".price",
                        Money.of("49.99", "GBP"), 900, Instant.EPOCH, null, false));

        create("GBP", "49.99", ".price").andExpect(status().isCreated());
        create("GBP", "49.99", "json-ld:[@type=Product]/offers/price").andExpect(status().isCreated());
    }

    @Test
    void validationErrorsNameTheFieldAndSayHowToFixIt() throws Exception {
        create("GBP", "0", ".price")
                .andExpect(status().isBadRequest())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .jsonPath("$.errors.threshold").value("The alert price must be more than zero"));
    }

    private ResultActions create(String currency, String threshold, String selector) throws Exception {
        String body = """
                {"url": "https://shop.example/a", "selector": "%s", "threshold": %s,
                 "currency": "%s", "intervalSeconds": 900}""".formatted(selector, threshold, currency);
        return mvc.perform(post("/targets").contentType(MediaType.APPLICATION_JSON).content(body));
    }
}
