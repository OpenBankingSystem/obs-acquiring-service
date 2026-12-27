package ua.obs.acquiring.interfaces.http;

import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ua.obs.acquiring.application.OnlinePayments;
import ua.obs.acquiring.domain.Merchant;
import ua.obs.acquiring.domain.PaymentOrder;
import ua.obs.acquiring.domain.SavedCard;
import ua.obs.acquiring.interfaces.http.Views.ShopPayment;

/** For the server of a connected site, which authenticates with its key. Repeating an order returns the same payment. */
@RestController
@RequestMapping("/api/merchant/v1")
class ShopController {
    private final OnlinePayments payments;
    ShopController(OnlinePayments payments) { this.payments = payments; }

    @PostMapping("/payments") ShopPayment create(@AuthenticationPrincipal Merchant merchant, @RequestBody PaymentOrder order) { return ShopPayment.of(payments.create(merchant, order)); }
    @GetMapping("/payments/{id}") ShopPayment get(@AuthenticationPrincipal Merchant merchant, @PathVariable UUID id) { return ShopPayment.of(payments.get(merchant, id)); }

    @GetMapping("/customers/{customerId}/cards") List<SavedCard> cards(@AuthenticationPrincipal Merchant merchant, @PathVariable String customerId) { return payments.cards(merchant, customerId); }
    @DeleteMapping("/customers/{customerId}/cards/{cardId}") @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@AuthenticationPrincipal Merchant merchant, @PathVariable String customerId, @PathVariable UUID cardId) { payments.deleteCard(merchant, customerId, cardId); }
}
