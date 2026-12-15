package com.financialcoach.accounts;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.financialcoach.shared.Money;
import java.time.Instant;
import java.util.UUID;

/**
 * {@code Account} schema of openapi.yaml. {@code monthly_budget} is always present, null when unset.
 * Public because other modules return it too (accounts created by the CSV import).
 */
public record AccountResponse(
        UUID id,
        String name,
        String monthlyBudget,
        @JsonProperty("is_favorite") boolean isFavorite,
        Instant createdAt,
        Instant updatedAt) {

    static AccountResponse from(Account account) {
        return new AccountResponse(
                account.getId(),
                account.getName(),
                Money.format(account.getMonthlyBudget()),
                account.isFavorite(),
                account.getCreatedAt(),
                account.getUpdatedAt());
    }
}
