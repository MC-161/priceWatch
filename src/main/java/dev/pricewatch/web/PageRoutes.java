package dev.pricewatch.web;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * The UI's addresses. Each is a static page in {@code resources/static}; its script reads any id
 * from the address bar. Kept apart from the JSON API, so {@code /targets/7} stays the API and
 * {@code /watch/7} is the page, and every page has an address that can be bookmarked or linked to.
 */
@Configuration(proxyBeanMethods = false)
class PageRoutes implements WebMvcConfigurer {

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        registry.addViewController("/add").setViewName("forward:/add.html");
        registry.addViewController("/watch/{id:\\d+}").setViewName("forward:/watch.html");
        registry.addViewController("/setup").setViewName("forward:/setup.html");
        registry.addViewController("/status").setViewName("forward:/status.html");
    }
}
