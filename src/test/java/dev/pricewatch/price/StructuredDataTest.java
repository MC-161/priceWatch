package dev.pricewatch.price;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.List;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.jupiter.api.Test;

class StructuredDataTest {

    private static Document page(String... jsonLd) {
        StringBuilder html = new StringBuilder("<html><head>");
        for (String j : jsonLd) {
            html.append("<script type=\"application/ld+json\">").append(j).append("</script>");
        }
        return Jsoup.parse(html.append("</head><body><div id=app></div></body></html>").toString());
    }

    // Shaped like John Lewis: a product group whose variants each have several offers, told apart by SKU.
    private static final String PRODUCT_GROUP = """
            {"@context":"https://schema.org/","@type":"ProductGroup","name":"Pixel Pro","url":"https://shop.example/pixel",
             "hasVariant":[
               {"@type":"Product","name":"Pixel Pro, Obsidian","color":"Obsidian","url":"https://shop.example/pixel/obsidian",
                "offers":[{"@type":"Offer","sku":"111","price":"999.00","priceCurrency":"GBP","availability":"https://schema.org/InStock"},
                          {"@type":"Offer","sku":"112","price":"1119.00","priceCurrency":"GBP","availability":"https://schema.org/OutOfStock"}]},
               {"@type":"Product","name":"Pixel Pro, Fog","color":"Fog","url":"https://shop.example/pixel/fog",
                "offers":[{"@type":"Offer","sku":"121","price":"915.00","priceCurrency":"GBP"}]}]}
            """;

    @Test
    void findsEveryOfferAndEachSelectorReadsItsOwnPrice() {
        Document doc = page(PRODUCT_GROUP);
        List<StructuredData.Offer> offers = StructuredData.offers(doc);

        assertThat(offers).extracting(StructuredData.Offer::price)
                .containsExactly(new BigDecimal("999.00"), new BigDecimal("1119.00"), new BigDecimal("915.00"));
        for (var o : offers) {
            assertThat(StructuredData.read(doc, o.selector())).hasValueSatisfying(v -> assertThat(new BigDecimal(v)).isEqualByComparingTo(o.price()));
        }
        assertThat(offers.get(0).label()).isEqualTo("Pixel Pro, Obsidian, SKU 111");
        assertThat(offers.get(1).label()).isEqualTo("Pixel Pro, Obsidian, SKU 112, out of stock");
        assertThat(offers.get(0).currency()).isEqualTo("GBP");
    }

    @Test
    void selectorsNameItemsBySkuNotPositionSoReorderingDoesNotSwapPrices() {
        String obsidian = "{\"@type\":\"Product\",\"name\":\"Obsidian\",\"offers\":{\"sku\":\"111\",\"price\":\"999.00\",\"priceCurrency\":\"GBP\"}}";
        String fog = "{\"@type\":\"Product\",\"name\":\"Fog\",\"offers\":{\"sku\":\"121\",\"price\":\"%s\",\"priceCurrency\":\"GBP\"}}";
        String before = "{\"@type\":\"ProductGroup\",\"hasVariant\":[" + obsidian + "," + fog.formatted("915.00") + "]}";
        String after = "{\"@type\":\"ProductGroup\",\"hasVariant\":[" + fog.formatted("899.00") + "," + obsidian + "]}";

        String selector = StructuredData.offers(page(before)).get(1).selector();
        assertThat(selector).isEqualTo("json-ld:[@type=ProductGroup]/hasVariant/[name=Fog]/offers/price");
        assertThat(StructuredData.read(page(after), selector)).contains("899.00"); // Fog's new price, not Obsidian's
    }

    @Test
    void aRangeIsMarkedAsTheLowestOfSeveralOptions() {
        var offers = StructuredData.offers(page("""
                {"@type":"Product","name":"MacBook Air","offers":[{"@type":"AggregateOffer","lowPrice":1299.00,"highPrice":4257.98,"priceCurrency":"GBP"}]}
                """));
        assertThat(offers).singleElement().satisfies(o -> {
            assertThat(o.lowestOfRange()).isTrue();
            assertThat(o.selector()).endsWith("/lowPrice");
            assertThat(o.price()).isEqualByComparingTo("1299");
        });
    }

    @Test
    void relatedProductsAndStrikethroughPricesAreMarked() {
        var offers = StructuredData.offers(page("""
                {"@type":"Product","name":"Mouse","offers":{"@type":"Offer","price":"79.99","priceCurrency":"GBP",
                   "priceSpecification":{"@type":"UnitPriceSpecification","priceType":"https://schema.org/StrikethroughPrice","price":"99.99","priceCurrency":"GBP"}},
                 "isRelatedTo":[{"@type":"Product","name":"Mouse pad","offers":{"@type":"Offer","price":"9.99","priceCurrency":"GBP"}}]}
                """));
        assertThat(offers).extracting(o -> o.price().toPlainString() + (o.oldPrice() ? " old" : "") + (o.otherProduct() ? " other" : ""))
                .containsExactly("79.99", "99.99 old", "9.99 other");
    }

    @Test
    void graphsAndTopLevelListsAreFlattenedAndBrokenBlocksSkipped() {
        Document doc = page("{ not json", """
                {"@context":"https://schema.org","@graph":[{"@type":"BreadcrumbList"},{"@type":"Product","name":"Kettle","offers":{"@type":"Offer","price":25,"priceCurrency":"gbp"}}]}
                """);
        var o = StructuredData.offers(doc);
        assertThat(o).singleElement().satisfies(x -> {
            assertThat(x.selector()).isEqualTo("json-ld:[name=Kettle]/offers/price");
            assertThat(x.currency()).isEqualTo("GBP");
        });
        assertThat(StructuredData.read(doc, o.get(0).selector())).contains("25");
    }

    @Test
    void valuesWithSlashesAreEncodedSoTheyRoundTrip() {
        Document doc = page("""
                [{"@type":"Product","url":"https://a.example/x/y]z","offers":{"price":"5.00","priceCurrency":"GBP"}},
                 {"@type":"Product","url":"https://a.example/other","offers":{"price":"6.00","priceCurrency":"GBP"}}]
                """);
        var first = StructuredData.offers(doc).get(0);
        assertThat(first.selector()).startsWith("json-ld:[url=https:%2F%2Fa.example%2Fx%2Fy%5Dz]");
        assertThat(StructuredData.read(doc, first.selector())).contains("5.00");
    }

    @Test
    void missingPathsReadAsEmptyNotAsAnError() {
        Document doc = page(PRODUCT_GROUP);
        assertThat(StructuredData.read(doc, "json-ld:[sku=nope]/offers/price")).isEmpty();
        assertThat(StructuredData.read(doc, "json-ld:0/hasVariant")).isEmpty(); // a list, not a value
        assertThat(StructuredData.read(page(), "json-ld:0/offers/price")).isEmpty();
    }

    @Test
    void malformedSelectorsAreRefused() {
        assertThatThrownBy(() -> StructuredData.validate("json-ld:")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> StructuredData.validate("json-ld:a//b")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> StructuredData.validate("json-ld:[sku]/price")).isInstanceOf(IllegalArgumentException.class);
        StructuredData.validate("json-ld:[@type=Product]/offers/0/price");
    }
}
