package com.mannschaft.app.auth.devtools;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.EncryptionService;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** ローカル開発用テストユーザー作成。 */
@Component
@Profile("create-test-user")
public class CreateTestUserRunner implements CommandLineRunner {
    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final EncryptionService encryptionService;

    public CreateTestUserRunner(UserRepository users, PasswordEncoder passwordEncoder, EncryptionService encryptionService) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.encryptionService = encryptionService;
    }

    @Override
    @Transactional
    public void run(String... args) {
        String email = "test@example.com";
        var existing = users.findByEmail(email);
        if (existing.isPresent()) {
            existing.get().activate();
            System.out.println("=== Test user already exists. Status updated to ACTIVE. ===");
        } else {
            UserEntity user = UserEntity.builder().email(email)
                    .passwordHash(passwordEncoder.encode("Test1234!"))
                    .lastName("テスト").firstName("太郎").displayName("テスト太郎")
                    .lastNameHash(encryptionService.hmac("テスト"))
                    .firstNameHash(encryptionService.hmac("太郎"))
                    .status(UserEntity.UserStatus.ACTIVE).locale("ja").timezone("Asia/Tokyo")
                    .isSearchable(true).build();
            users.save(user);
            System.out.println("=== Test user created! ===");
        }
        System.out.println("  Email:    test@example.com");
        System.out.println("  Password: Test1234!");
    }
}
