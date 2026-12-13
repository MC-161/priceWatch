package dev.pricewatch.poll;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

class RobotCheckTest {

    @ParameterizedTest
    @ValueSource(strings = {
            // Amazon's interstitial, as served during testing (text only)
            "<html><title>Amazon.co.uk</title><body>Click the button below to continue shopping <button>Continue shopping</button></body></html>",
            "<html><title>Just a moment...</title><body>Checking your browser before accessing</body></html>",
            "<html><body><h1>Pardon Our Interruption</h1></body></html>",
            "<html><body><form><div class='g-recaptcha'></div>Please complete the CAPTCHA</form></body></html>",
    })
    void robotChecksAreRecognised(String page) {
        assertThat(RobotCheck.in(page)).hasValue("the shop showed a robot check instead of the page");
    }

    @Test
    void anOrdinaryProductPageIsNot() {
        assertThat(RobotCheck.in("<html><body><h1>Keyboard</h1><span class='price'>£77.49</span></body></html>")).isEmpty();
    }

    @Test
    void aBigPageThatMerelyMentionsCaptchaIsNot() {
        String big = "<html><body>" + "<p>product details</p>".repeat(3000) + "We use reCAPTCHA on checkout</body></html>";
        assertThat(RobotCheck.in(big)).isEmpty();
    }
}
