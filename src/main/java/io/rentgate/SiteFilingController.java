package io.rentgate;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class SiteFilingController {
    private final Filing filing;

    public SiteFilingController(@Value("${RENT_GATE_ICP_FILING:}") String icp,
                                @Value("${RENT_GATE_PUBLIC_SECURITY_FILING:}") String publicSecurity) {
        this.filing = new Filing(icp.strip(), publicSecurity.strip());
    }

    public record Filing(String icp, String publicSecurity) {}

    @GetMapping("/api/public/site-filing")
    public Filing filing() {
        return filing;
    }
}
