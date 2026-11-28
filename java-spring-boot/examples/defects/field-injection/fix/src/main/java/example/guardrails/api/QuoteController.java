package example.guardrails.api;

import example.guardrails.service.PriceService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class QuoteController {
  private final PriceService priceService;

  public QuoteController(PriceService priceService) {
    this.priceService = priceService;
  }

  @GetMapping("/quote")
  public long quote(@RequestParam long unitPriceCents) {
    return priceService.subtotal(unitPriceCents, 1);
  }
}
