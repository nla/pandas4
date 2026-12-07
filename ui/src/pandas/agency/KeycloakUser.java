package pandas.agency;

import java.util.Map;
import java.util.List;
import java.util.Locale;

record KeycloakUser(
        String id,
        String username,
        String firstName,
        String lastName,
        String email,
        Boolean enabled,
        Map<String, String> attributes,
        List<KeycloakCredential> credentials
) {
    public static KeycloakUser from(User user, List<KeycloakCredential> credentials) {
        Map<String, String> attributes = Map.of("agencyId", Long.toString(user.getAgency().getId()),
                "accessLevel", user.getRole().getType());
        return new KeycloakUser(null,
                user.getUserid().toLowerCase(Locale.ROOT),
                user.getNameGiven(),
                user.getNameFamily(),
                user.getEmail(),
                user.isActive(),
                attributes,
                credentials);
    }
}
