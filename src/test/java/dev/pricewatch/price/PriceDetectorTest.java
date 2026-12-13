package dev.pricewatch.price;

import static org.assertj.core.api.Assertions.assertThat;

import dev.pricewatch.price.PriceDetector.Candidate;
import java.util.Currency;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class PriceDetectorTest {

    final PriceParser parser = new PriceParser();
    final PriceDetector detector = new PriceDetector(parser, new ObjectMapper());

    static final String SHOP = """
            <html><head>
              <title>Keychron K2 | Shop</title>
              <meta property="og:title" content="Keychron K2 Mechanical Keyboard">
              <script type="application/ld+json">
                {"@context":"https://schema.org","@type":"Product","name":"Keychron K2",
                 "offers":{"@type":"Offer","price":"77.49","priceCurrency":"GBP"}}
              </script>
            </head><body>
              <div class="basket">Basket: <span class="basket-total">£12.00</span></div>
              <div class="product">
                <span class="badge">£5 off</span>
                <p class="pricing">RRP <del class="was">£99.99</del></p>
                <p class="pricing"><span class="price now">£77.49</span></p>
              </div>
            </body></html>""";

    @Test
    void theRealPriceComesFirstAndAgreesWithStructuredData() {
        var d = detector.detect(SHOP);

        assertThat(d.title()).isEqualTo("Keychron K2 Mechanical Keyboard");
        assertThat(d.currency()).isEqualTo("GBP");
        assertThat(d.structuredPrice()).isEqualByComparingTo("77.49");
        Candidate first = d.candidates().getFirst();
        assertThat(first.price()).isEqualByComparingTo("77.49");
        assertThat(first.matchesStructuredData()).isTrue();
        assertThat(first.looksLikeOldPrice()).isFalse();
    }

    @Test
    void anOldPriceIsFlaggedAndADiscountIsNotOffered() {
        var d = detector.detect(SHOP);

        assertThat(d.candidates()).filteredOn(c -> c.price().compareTo(new java.math.BigDecimal("99.99")) == 0)
                .singleElement().satisfies(c -> assertThat(c.looksLikeOldPrice()).isTrue());
        // "£5 off" isn't offered at all: the poller refuses to read it as a price.
        assertThat(d.candidates()).noneMatch(c -> c.price().compareTo(new java.math.BigDecimal("5")) == 0);
    }

    @Test
    void aBasketTotalIsFlaggedAsAnotherAmount() {
        var d = detector.detect(SHOP);

        assertThat(d.candidates()).filteredOn(c -> c.price().compareTo(new java.math.BigDecimal("12.00")) == 0)
                .singleElement().satisfies(c -> assertThat(c.looksLikeOtherAmount()).isTrue());
        assertThat(d.candidates().getFirst().looksLikeOtherAmount()).isFalse();
    }

    @Test
    void everySuggestedSelectorPollsToTheSamePrice() {
        // What the person picks must be exactly what the poller will read.
        var d = detector.detect(SHOP);

        assertThat(d.candidates()).isNotEmpty().allSatisfy(c ->
                assertThat(parser.parse(SHOP, c.selector(), Currency.getInstance("GBP")))
                        .hasValueSatisfying(m -> assertThat(m.amount()).isEqualByComparingTo(c.price())));
    }

    @Test
    void metaTagsAreFoundAndPreferred() {
        String html = """
                <html><head><meta itemprop="price" content="19.99"><meta itemprop="priceCurrency" content="EUR"></head>
                <body><span class="cost">€19.99</span></body></html>""";

        var d = detector.detect(html);

        assertThat(d.currency()).isEqualTo("EUR");
        assertThat(d.candidates().getFirst().origin()).isEqualTo("meta");
        assertThat(d.candidates().getFirst().selector()).isEqualTo("meta[itemprop=price]");
    }

    @Test
    void theProductPictureIsFoundAndMadeAbsolute() {
        String html = """
                <html><head><meta property="og:image" content="/img/k2.jpg"></head><body><span class="price">£77.49</span></body></html>""";

        assertThat(detector.detect(html, "https://shop.example/p/k2").imageUrl()).isEqualTo("https://shop.example/img/k2.jpg");
        assertThat(detector.imageOf("<html><script type='application/ld+json'>{\"@type\":\"Product\",\"image\":[\"https://cdn.example/k2.png\"]}</script></html>",
                "https://shop.example/p/k2")).isEqualTo("https://cdn.example/k2.png");
        assertThat(detector.imageOf("<html><body>no picture</body></html>", "https://shop.example/")).isNull();
    }

    /** The shape of a real Amazon product page, as fetched during testing (trimmed to what matters). */
    static final String AMAZON_LIKE = """
            <html><body>
              <span id="productTitle">Logitech MX Master 3S Wireless Mouse</span>
              <div id="corePrice_feature_div">
                <span class="a-price aok-align-center"><span class="a-offscreen">£78.49</span>
                  <span aria-hidden="true"><span class="a-price-whole">78<span class="a-price-decimal">.</span></span><span class="a-price-fraction">49</span></span></span>
              </div>
              <div id="attach-warranty-display"><span>2-year product care</span> <span id="attach-warranty-card-price">£5.39</span></div>
              <div id="sims-fbt"><div class="a-carousel">
                <span class="a-price"><span class="a-offscreen">£52.99</span><span class="a-price-whole">52.</span><span class="a-price-fraction">99</span></span>
              </div></div>
            </body></html>""";

    @Test
    void aSplitPriceIsWatchedWholeNotAsItsPieces() {
        var d = detector.detect(AMAZON_LIKE);

        Candidate first = d.candidates().getFirst();
        assertThat(first.price()).isEqualByComparingTo("78.49");
        assertThat(parser.parse(AMAZON_LIKE, first.selector(), Currency.getInstance("GBP")))
                .hasValueSatisfying(m -> assertThat(m.amount()).isEqualByComparingTo("78.49"));
        assertThat(d.candidates()).extracting(c -> c.price().stripTrailingZeros().toPlainString())
                .as("never just the pounds or just the pence").doesNotContain("78", "49");
    }

    @Test
    void warrantiesAndOtherProductsAreFlagged() {
        var d = detector.detect(AMAZON_LIKE);

        assertThat(d.candidates()).filteredOn(c -> c.price().compareTo(new java.math.BigDecimal("5.39")) == 0)
                .allSatisfy(c -> assertThat(c.looksLikeOtherAmount()).as("product care add-on").isTrue());
        assertThat(d.candidates()).filteredOn(c -> c.price().compareTo(new java.math.BigDecimal("52.99")) == 0)
                .allSatisfy(c -> assertThat(c.looksLikeOtherAmount()).as("frequently bought together").isTrue());
    }

    @Test
    void aNumberWithoutACurrencyIsNotAPrice() {
        String html = "<html><body><h1>Mouse</h1><span class='price'>£78.49</span><span class='a-color-price'>Only 13 left in stock.</span></body></html>";

        assertThat(detector.detect(html).candidates()).extracting(c -> c.price().stripTrailingZeros().toPlainString())
                .containsExactly("78.49");
    }

    @Test
    void aDiscontinuedProductsSuggestedReplacementsAreFlagged() {
        // Scan's page for a discontinued product shows only other products' prices.
        String html = """
                <html><body><h1>Logitech MX Master 3S Bluetooth Edition</h1><p>This product is no longer available</p>
                <div class="infoSuggestedReplacements"><ul class="product-group">
                  <li class="product"><span class="price">£199.99</span></li>
                  <li class="product"><span class="price">£69.98</span></li>
                </ul></div></body></html>""";

        var d = detector.detect(html);
        assertThat(d.candidates()).isNotEmpty().allSatisfy(c -> assertThat(c.looksLikeOtherAmount()).isTrue());
        assertThat(d.unavailable()).isTrue();
    }

    @Test
    void anOutOfStockAmazonListingIsSaidToBeUnavailable() {
        String html = """
                <html><body><div id="centerCol"><span id="productTitle">Logitech MX Master 3S</span></div>
                <div id="availability"><span>Currently unavailable. We don't know when or if this item will be back in stock.</span></div>
                </body></html>""";
        assertThat(detector.detect(html).unavailable()).isTrue();
    }

    @Test
    void anInStockPageIsNotUnavailableEvenIfItsFiltersMentionStock() {
        String html = """
                <html><body><nav><label><input type=checkbox> Hide out of stock items</label></nav>
                <h1>Keyboard</h1><span class="price">£77.49</span>
                <link itemprop="availability" href="https://schema.org/InStock"></body></html>""";
        assertThat(detector.detect(html).unavailable()).isFalse();
    }

    @Test
    void aPageWithNoPriceGivesNoCandidates() {
        var d = detector.detect("<html><body><h1>About us</h1><p>Founded in 1999.</p></body></html>");

        assertThat(d.candidates()).isEmpty();
    }

    @Test
    void currencyIsGuessedFromSymbolsWhenThePageDoesNotSay() {
        var d = detector.detect("<html><body><span class='amount'>$42.00</span></body></html>");

        assertThat(d.currency()).isEqualTo("USD");
        assertThat(d.candidates()).singleElement().satisfies(c -> assertThat(c.price()).isEqualByComparingTo("42.00"));
    }

    @Test
    void whenTheDataAndThePageAgreeTheDataIsWatchedBecauseItSurvivesRedesigns() {
        Candidate first = detector.detect(SHOP).candidates().getFirst();

        assertThat(first.origin()).isEqualTo("data");
        assertThat(first.selector()).isEqualTo("json-ld:[name=Keychron K2]/offers/price");
        assertThat(first.matchesStructuredData()).as("the visible page shows it too").isTrue();
        assertThat(first.text()).isEqualTo("£77.49");
        assertThat(parser.parse(SHOP, first.selector(), Currency.getInstance("GBP"))).hasValueSatisfying(
                m -> assertThat(m.amount()).isEqualByComparingTo("77.49"));
    }

    // A JavaScript app: the HTML is an empty shell, but the product data is there for search engines.
    static final String JS_APP = """
            <html><head><title>MacBook Air</title>
              <script type="application/ld+json">
                {"@context":"https://schema.org","@type":"Product","name":"MacBook Air",
                 "offers":[{"@type":"AggregateOffer","lowPrice":1299.00,"highPrice":4257.98,"priceCurrency":"GBP"}]}
              </script>
            </head><body><div id="app"></div>
              <div class="finance">Purchase amount £1,200.00</div><div class="finance">Monthly Payment £107.72</div>
              <script src="/app.js"></script></body></html>""";

    @Test
    void aPageDrawnByJavaScriptIsStillReadFromItsProductData() {
        var d = detector.detect(JS_APP);

        Candidate first = d.candidates().getFirst();
        assertThat(first.price()).isEqualByComparingTo("1299");
        assertThat(first.context()).isEqualTo("Lowest of several options: MacBook Air");
        assertThat(d.candidates()).filteredOn(c -> !c.origin().equals("data"))
                .as("a finance calculator's example amounts").allMatch(Candidate::looksLikeOtherAmount);
    }

    @Test
    void theVariantThePageShowsComesBeforeOtherVariants() {
        // Two variants in the data; the page shows only the first. The unshown one is not preferred.
        String html = """
                <html><head><script type="application/ld+json">
                  {"@type":"ProductGroup","name":"Phone","hasVariant":[
                    {"@type":"Product","name":"Phone 128GB","offers":{"@type":"Offer","sku":"A","price":"999.00","priceCurrency":"GBP"}},
                    {"@type":"Product","name":"Phone 256GB","offers":{"@type":"Offer","sku":"B","price":"1119.00","priceCurrency":"GBP"}}]}
                </script></head><body><h1>Phone</h1><p class="price">£999.00</p></body></html>""";
        var cands = detector.detect(html).candidates();

        assertThat(cands.getFirst().selector()).isEqualTo("json-ld:[name=Phone]/hasVariant/[name=Phone 128GB]/offers/price");
        assertThat(cands).extracting(c -> c.price().stripTrailingZeros().toPlainString()).containsSubsequence("999", "1119");
    }
}
