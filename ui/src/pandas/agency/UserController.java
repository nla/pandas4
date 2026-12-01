package pandas.agency;

import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.client.RestClientException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import pandas.collection.TitleRepository;
import pandas.core.NotFoundException;
import pandas.core.PandasPermissionEvaluator;
import pandas.core.Privileges;
import pandas.core.Role;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static pandas.core.Utils.trimToNull;

@Controller
public class UserController {
    private final Logger log = LoggerFactory.getLogger(UserController.class);
    private final UserRepository userRepository;
    private final TitleRepository titleRepository;
    private final UserService userService;
    private final KeycloakAdminClient keycloakAdminClient;
    private final PandasPermissionEvaluator permissionEvaluator;
    private final boolean hidePasskeyUi;

    public UserController(UserRepository userRepository, TitleRepository titleRepository, UserService userService,
                          PandasPermissionEvaluator permissionEvaluator,
                          @Value("${HIDE_PASSKEY_UI:false}") boolean hidePasskeyUi,
                          @Autowired(required = false) KeycloakAdminClient keycloakAdminClient) {
        this.userRepository = userRepository;
        this.titleRepository = titleRepository;
        this.userService = userService;
        this.permissionEvaluator = permissionEvaluator;
        this.hidePasskeyUi = hidePasskeyUi;
        this.keycloakAdminClient = keycloakAdminClient;
    }

    @GetMapping("/users/{userid}")
    public String view(@PathVariable("userid") String userid, Authentication authentication, Model model) {
        User user = userRepository.findByUserid(userid).orElseThrow(NotFoundException::new);
        model.addAttribute("user", user);
        model.addAttribute("titles", titleRepository.findFirst20ByOwnerOrderByRegDateDesc(user));
        model.addAttribute("titleCount", titleRepository.countByOwner(user));
        boolean passkeyUiAvailable = keycloakAdminClient != null && !hidePasskeyUi;
        model.addAttribute("passkeyUiAvailable", passkeyUiAvailable);
        if (passkeyUiAvailable && permissionEvaluator.hasPermission(authentication, user, "edit")) {
            try {
                model.addAttribute("passkeys", keycloakAdminClient.getPasskeys(userid));
            } catch (RestClientException | IllegalStateException e) {
                log.warn("Could not load passkeys for user {}", userid, e);
                model.addAttribute("passkeyError", "Could not load passkeys.");
            }
        }
        return "UserView";
    }

    @GetMapping("/users/new")
    @PreAuthorize("hasPermission(#agency, 'create-user')")
    public String newForm(@RequestParam("agency") Agency agency, Model model) {
        model.addAttribute("form", UserEditForm.of(new User(agency)));
        model.addAttribute("allowedRoles", getRoleNamesAllowedForCurrentUser());
        return "UserEdit";
    }


    @PostMapping("/users/new")
    @PreAuthorize("hasPermission(#agency, 'create-user')")
    public String create(@Valid UserEditForm form, @RequestParam("agency") Agency agency, Authentication authentication) {
        User user = new User(agency);
        String userid = keycloakAdminClient != null && keycloakAdminClient.isSavingUsersToKeycloak()
                ? trimToNull(form.userid()) : form.userid();
        if (userRepository.findByUserid(userid).isPresent()) {
            throw new IllegalArgumentException("User already exists");
        }
        return save(form, authentication, user);
    }

    @GetMapping("/users/{userid}/edit")
    @PreAuthorize("hasPermission(#userid, 'User', 'edit')")
    public String edit(@PathVariable("userid") String userid, Model model) {
        User user = userRepository.findByUserid(userid).orElseThrow(NotFoundException::new);
        model.addAttribute("user", user);
        model.addAttribute("form", UserEditForm.of(user));
        model.addAttribute("allowedRoles", getRoleNamesAllowedForCurrentUser());
        boolean editingSelf = user.equals(userService.getCurrentUser());
        model.addAttribute("editingSelf", editingSelf);
        model.addAttribute("changePasswordViaOpenid", editingSelf && userService.loggedInViaOpenid());
        model.addAttribute("keycloakUserManagement", keycloakAdminClient != null && keycloakAdminClient.isSavingUsersToKeycloak());
        return "UserEdit";
    }

    @PostMapping("/users/{userid}/edit")
    @PreAuthorize("hasPermission(#userid, 'User', 'edit')")
    public String update(@PathVariable("userid") String userid, @Valid UserEditForm form, Authentication authentication) {
        User user = userRepository.findByUserid(userid).orElseThrow(NotFoundException::new);
        if (keycloakAdminClient != null && keycloakAdminClient.isSavingUsersToKeycloak()
                && !Objects.equals(user.getUserid(), trimToNull(form.userid()))) {
            throw new AccessDeniedException("Usernames cannot be changed while users are saved to Keycloak");
        }
        return save(form, authentication, user);
    }

    @PostMapping("/users/{userid}/passkeys/register")
    @PreAuthorize("hasPermission(#userid, 'User', 'edit')")
    public String sendPasskeyRegistrationEmail(@PathVariable("userid") String userid, RedirectAttributes redirectAttributes) {
        if (keycloakAdminClient == null) throw new NotFoundException();
        User user = userRepository.findByUserid(userid).orElseThrow(NotFoundException::new);
        if (!user.isActive()) {
            redirectAttributes.addFlashAttribute("danger", "Cannot send registration email (user not enabled).");
            return "redirect:/users/" + userid;
        }
        try {
            keycloakAdminClient.sendPasskeyRegistrationEmail(userid);
            redirectAttributes.addFlashAttribute("info", "Passkey registration email sent.");
        } catch (RestClientException | IllegalStateException e) {
            log.warn("Could not send passkey registration email for user {}", userid, e);
            redirectAttributes.addFlashAttribute("danger", "Could not send registration email.");
        }
        return "redirect:/users/" + userid;
    }

    @PostMapping("/users/{userid}/passkeys/remove")
    @PreAuthorize("hasPermission(#userid, 'User', 'edit')")
    public String removePasskeys(@PathVariable("userid") String userid,
                                 @RequestParam(value = "credentialId", required = false) List<String> credentialIds,
                                 RedirectAttributes redirectAttributes) {
        if (keycloakAdminClient == null) throw new NotFoundException();
        try {
            int removed = keycloakAdminClient.removePasskeys(userid, credentialIds);
            redirectAttributes.addFlashAttribute("info", "Removed " + removed + " passkey(s).");
        } catch (IllegalArgumentException e) {
            redirectAttributes.addFlashAttribute("danger", "Select passkeys to delete. (None were removed.)");
        } catch (KeycloakAdminClient.PasskeyRemovalException e) {
            log.warn("Could not remove all selected passkeys for user {}", userid, e);
            redirectAttributes.addFlashAttribute("danger", "Could not remove all selected passkeys. " + e.getRemovedCount() + " were removed.");
        } catch (RestClientException | IllegalStateException e) {
            log.warn("Could not remove passkeys for user {}", userid, e);
            redirectAttributes.addFlashAttribute("danger", "Could not remove the selected passkeys.");
        }
        return "redirect:/users/" + userid;
    }

    @PostMapping("/users/{userid}/delete")
    @PreAuthorize("hasPermission(#userid, 'User', 'edit')")
    public String delete(@PathVariable("userid") String userid) {
        User user = userRepository.findByUserid(userid).orElseThrow();
        userRepository.delete(user);
        return "redirect:/agencies/" + user.getAgency().getId();
    }

    private String save(UserEditForm form, Authentication authentication, User user) {
        if (form.roleType() != null && !getRoleNamesAllowedForCurrentUser().containsKey(form.roleType())) {
            throw new AccessDeniedException("cannot set access level higher than own level");
        }
        if (form.agency() != null && !Objects.equals(form.agency().getId(), user.getAgency().getId()) &&
                !authentication.getAuthorities().contains(Privileges.EDIT_ALL_USERS)) {
            throw new AccessDeniedException("not allowed to change agency");
        }
        boolean newUser = user.getId() == null;
        boolean editingSelf = user.equals(userService.getCurrentUser());
        form.applyTo(user, editingSelf);

        if (keycloakAdminClient != null) {
            // If this is a new user, and we aren't creating users via the Keycloak API, we need to first save the user
            // to the database so the Keycloak plugin can see it. Otherwise, Keycloak will complain the user doesn't
            // exist when we try to set the password for the first time.
            // This can be removed when we stop using the PANDAS keycloak plugin.
            if (!keycloakAdminClient.isSavingUsersToKeycloak() && user.getId() == null) {
                userRepository.save(user);
            }

            if (newUser && keycloakAdminClient.isSavingUsersToKeycloak()) {
                keycloakAdminClient.createNewUser(user);
            } else {
                keycloakAdminClient.saveUser(user);
            }
            user.setPassword(null); // password is stored in Keycloak so don't save it to PANDAS DB
        }

        userRepository.save(user);
        return "redirect:/users/" + user.getUserid();
    }

    /**
     * Returns a type to title map of the roles the current user is allowed to set, that is their level and lower.
     */
    public Map<String, String> getRoleNamesAllowedForCurrentUser() {
        String currentRoleType = userService.getCurrentUser().getRole().getType();
        var allowedRoleNames = new LinkedHashMap<String, String>();
        for (var entry : Role.titles.entrySet()) {
            allowedRoleNames.put(entry.getKey(), entry.getValue());
            if (entry.getKey().equalsIgnoreCase(currentRoleType)) {
                return allowedRoleNames;
            }
        }
        return Map.of();
    }
}
