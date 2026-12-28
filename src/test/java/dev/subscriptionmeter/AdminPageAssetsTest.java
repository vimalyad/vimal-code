package dev.subscriptionmeter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import dev.subscriptionmeter.portal.*;
import dev.subscriptionmeter.web.AdminPageController;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

class AdminPageAssetsTest {
    @Test void aReleaseLoadsSharedScriptsAndItsOwnIcon() throws Exception {
        String release="a".repeat(40);
        var sessions=mock(SessionService.class);var accounts=mock(AccountRepository.class);var account=mock(Account.class);
        when(sessions.authenticate(any())).thenReturn("owner");
        when(accounts.byId("owner")).thenReturn(Optional.of(account));when(account.role()).thenReturn("admin");
        var controller=new AdminPageController(sessions,accounts);
        ReflectionTestUtils.setField(controller,"release",release);
        String html=controller.page(new MockHttpServletRequest()).getBody().getContentAsString(StandardCharsets.UTF_8);
        assertThat(html).contains("src=\"/assets/releases/shared/react/admin-","href=\"/assets/releases/"+release+"/vimal-code.svg\"")
                .doesNotContain("\"/assets/react/",release+"/react/");
    }
}
