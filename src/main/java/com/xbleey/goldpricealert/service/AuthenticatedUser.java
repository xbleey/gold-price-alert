package com.xbleey.goldpricealert.service;

import java.security.Principal;

public record AuthenticatedUser(Long userId, String username, String role) implements Principal {

    @Override
    public String getName() {
        return username;
    }
}
