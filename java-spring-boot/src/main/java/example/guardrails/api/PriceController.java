package example.guardrails.api;

import example.guardrails.service.PriceService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class PriceController {
  private final PriceService priceService;

  public PriceController(PriceService priceService) {
    this.priceService = priceService;
  }

  @GetMapping("/subtotal")
  public long subtotal(@Valid @ModelAttribute SubtotalRequest request) {
    return priceService.subtotal(request.unitPriceCents(), request.quantity());
  }
}
