package example.guardrails.api;

import example.guardrails.service.PriceService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class QuoteController {
  @Autowired private PriceService priceService;

  @GetMapping("/quote")
  public long quote(@RequestParam long unitPriceCents) {
    return priceService.subtotal(unitPriceCents, 1);
  }
}
