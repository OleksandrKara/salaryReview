package com.salonreview.deposit;

import com.salonreview.square.SquareClientProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.List;

/** Writes to the log whether the Square connection may create invoices, so a missing permission is seen before a manager hits it. */
@Component
public class DepositScopeCheck {

    private static final Logger log = LoggerFactory.getLogger(DepositScopeCheck.class);

    private final DepositInvoiceService deposits;
    private final SquareClientProvider squares;

    public DepositScopeCheck(DepositInvoiceService deposits, SquareClientProvider squares) {
        this.deposits = deposits;
        this.squares = squares;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void check() {
        for (long businessId : deposits.businesses()) {
            try {
                List<String> scopes = squares.forBusiness(businessId).tokenScopes();
                if (scopes.isEmpty()) {
                    log.info("Deposit invoices, business {}: Square did not list the token's permissions", businessId);
                } else {
                    boolean ok = scopes.contains("INVOICES_WRITE") && scopes.contains("ORDERS_WRITE") && scopes.contains("CUSTOMERS_WRITE");
                    log.info("Deposit invoices, business {}: Square permissions {} ({})", businessId, scopes,
                            ok ? "can create invoices" : "MISSING one of INVOICES_WRITE, ORDERS_WRITE, CUSTOMERS_WRITE");
                }
            } catch (RuntimeException e) {
                log.info("Deposit invoices, business {}: could not read the Square token status: {}", businessId, e.getMessage());
            }
        }
    }
}
