package com.mannschaft.app.auth.service;

import com.mannschaft.app.common.EncryptionService;
import java.io.PrintStream;
import java.sql.SQLException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** 専用の DB 管理接続で、メール照合鍵の保守操作を一つだけ実行する。 */
public final class UserEmailRotationCli {
    private static final String USAGE = """
            ./gradlew rotateUserEmailLookup --args='<操作> <対象スキーマ> <操作UUID> <期待epoch> [追加引数]'
              begin <旧アカウント名> <旧アカウントの接続元> <現行アカウント名> <現行アカウントの接続元>
              backfill <ページサイズ>
              verify <ページサイズ> <予定件数>
              make-target-not-null
              mark-verified
              promote <昇格する鍵のID> <旧鍵の保持期限（UTC）> <承認参照>
              cut-back <以前の鍵のID> <切戻し後の保持期限（UTC）> <承認参照>
              begin-abort <中止の承認参照>
              begin-retirement
              make-old-nullable
              clear-page <ページサイズ>
              finish-retirement
            """;
    private static final String DB_PREFIX = "MANNSCHAFT_EMAIL_ROTATION_DB_";

    private UserEmailRotationCli() {
    }

    public static void main(String[] args) {
        int result = run(args, System.getenv(), System.out, System.err, UserEmailRotationMaintenance::new);
        if (result != 0) {
            System.exit(result);
        }
    }

    static int run(String[] args, Map<String, String> env, PrintStream out, PrintStream err,
            MaintenanceFactory factory) {
        if (args.length == 1 && "--help".equals(args[0])) {
            out.print(USAGE);
            return 0;
        }
        Request request;
        Settings settings;
        try {
            request = parse(args);
            settings = configure(env, request.schema());
        } catch (IllegalArgumentException | DateTimeParseException ignored) {
            err.println("操作引数または専用環境変数が不正です。");
            err.print(USAGE);
            return 2;
        }
        try {
            var maintenance = factory.create(settings.dataSource(), settings.keys(), settings.encryption());
            request.operation().execute(maintenance, out);
            return 0;
        } catch (SQLException | RuntimeException ignored) {
            // SQL、メール、鍵、資格情報が含まれ得る例外内容は端末へ出さない。
            err.println("メール照合鍵の保守処理に失敗しました。再実行の前に対象DBの状態と操作進捗を照会してください。");
            return 1;
        }
    }

    private static Request parse(String[] args) {
        if (args.length < 4 || !args[1].matches("[A-Za-z0-9_]{1,64}")) {
            throw new IllegalArgumentException();
        }
        UUID id = UUID.fromString(args[2]);
        if (!id.toString().equalsIgnoreCase(args[2])) {
            throw new IllegalArgumentException();
        }
        long epoch = nonnegative(args[3]);
        Operation operation = switch (args[0]) {
            case "begin" -> {
                requireArguments(args, 8);
                String oldUser = args[4];
                String oldHost = args[5];
                String writer = args[6];
                String writerHost = args[7];
                yield (maintenance, out) -> epoch(out, maintenance.begin(id, epoch, oldUser, oldHost, writer, writerHost));
            }
            case "backfill" -> {
                requireArguments(args, 5);
                int size = positive(args[4]);
                yield (maintenance, out) -> page(out, maintenance.backfill(id, epoch, size));
            }
            case "verify" -> {
                requireArguments(args, 6);
                int size = positive(args[4]);
                long expectedCount = nonnegative(args[5]);
                yield (maintenance, out) -> {
                    maintenance.verify(id, epoch, size, expectedCount);
                    done(out);
                };
            }
            case "make-target-not-null" -> {
                requireArguments(args, 4);
                yield (maintenance, out) -> {
                    maintenance.makeTargetNotNull(id, epoch);
                    done(out);
                };
            }
            case "mark-verified" -> {
                requireArguments(args, 4);
                yield (maintenance, out) -> epoch(out, maintenance.markVerified(id, epoch));
            }
            case "promote" -> {
                requireArguments(args, 7);
                String targetKeyId = args[4];
                Instant retainUntil = Instant.parse(args[5]);
                String approvalRef = args[6];
                yield (maintenance, out) ->
                        epoch(out, maintenance.promote(id, epoch, targetKeyId, retainUntil, approvalRef));
            }
            case "cut-back" -> {
                requireArguments(args, 7);
                String previousKeyId = args[4];
                Instant retainUntil = Instant.parse(args[5]);
                String approvalRef = args[6];
                yield (maintenance, out) ->
                        epoch(out, maintenance.cutBack(id, epoch, previousKeyId, retainUntil, approvalRef));
            }
            case "begin-abort" -> {
                requireArguments(args, 5);
                String approvalRef = args[4];
                yield (maintenance, out) -> epoch(out, maintenance.beginAbort(id, epoch, approvalRef));
            }
            case "begin-retirement" -> {
                requireArguments(args, 4);
                yield (maintenance, out) -> epoch(out, maintenance.beginRetirement(id, epoch));
            }
            case "make-old-nullable" -> {
                requireArguments(args, 4);
                yield (maintenance, out) -> {
                    maintenance.makeOldNullable(id, epoch);
                    done(out);
                };
            }
            case "clear-page" -> {
                requireArguments(args, 5);
                int size = positive(args[4]);
                yield (maintenance, out) -> page(out, maintenance.clearPage(id, epoch, size));
            }
            case "finish-retirement" -> {
                requireArguments(args, 4);
                yield (maintenance, out) -> epoch(out, maintenance.finishRetirement(id, epoch));
            }
            default -> throw new IllegalArgumentException();
        };
        return new Request(args[1], operation);
    }

    private static Settings configure(Map<String, String> env, String schema) {
        if (!schema.equals(required(env, DB_PREFIX + "SCHEMA"))) {
            throw new IllegalArgumentException();
        }
        String host = required(env, DB_PREFIX + "HOST");
        int port = positive(required(env, DB_PREFIX + "PORT"));
        if (!host.matches("[A-Za-z0-9][A-Za-z0-9.-]{0,252}|\\[[0-9A-Fa-f:]+\\]") || port > 65535) {
            throw new IllegalArgumentException();
        }
        String user = required(env, DB_PREFIX + "USER");
        String password = required(env, DB_PREFIX + "PASSWORD");
        String tlsMode = switch (host) {
            case "localhost", "127.0.0.1", "[::1]" -> "REQUIRED";
            default -> "VERIFY_IDENTITY";
        };
        String url = "jdbc:mysql://" + host + ":" + port + "/" + schema
                + "?sslMode=" + tlsMode + "&autoReconnect=false&connectTimeout=10000";
        var dataSource = new DriverManagerDataSource(url, user, password);

        String currentId = required(env, "MANNSCHAFT_USER_EMAIL_LOOKUP_KEY_ID");
        String nextId = required(env, "MANNSCHAFT_USER_EMAIL_LOOKUP_NEXT_KEY_ID");
        var decoder = Base64.getDecoder();
        byte[] encryptionKey = decoder.decode(required(env, "MANNSCHAFT_ENCRYPTION_KEY"));
        byte[] currentKey = decoder.decode(required(env, "MANNSCHAFT_USER_EMAIL_LOOKUP_KEY"));
        byte[] nextKey = decoder.decode(required(env, "MANNSCHAFT_USER_EMAIL_LOOKUP_NEXT_KEY"));
        try {
            var keys = new UserEmailKeySet(encryptionKey, currentId, currentKey, nextId, nextKey);
            // 暗号文の復号だけに使うため、共通 HMAC 鍵は管理コマンドへ渡さない。
            var encryption = new EncryptionService(encryptionKey, currentKey);
            return new Settings(dataSource, keys, encryption);
        } finally {
            Arrays.fill(encryptionKey, (byte) 0);
            Arrays.fill(currentKey, (byte) 0);
            Arrays.fill(nextKey, (byte) 0);
        }
    }

    private static void requireArguments(String[] args, int expected) {
        if (args.length != expected) {
            throw new IllegalArgumentException();
        }
        for (int i = 4; i < expected; i++) {
            if (args[i].isBlank()) {
                throw new IllegalArgumentException();
            }
        }
    }

    private static String required(Map<String, String> env, String name) {
        String value = env.get(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException();
        }
        return value;
    }

    private static int positive(String value) {
        int number = Integer.parseInt(value);
        if (number <= 0) {
            throw new IllegalArgumentException();
        }
        return number;
    }

    private static long nonnegative(String value) {
        long number = Long.parseLong(value);
        if (number < 0) {
            throw new IllegalArgumentException();
        }
        return number;
    }

    private static void done(PrintStream out) {
        out.println("保守操作が完了しました。");
    }

    private static void epoch(PrintStream out, long newEpoch) {
        out.println("epoch=" + newEpoch);
    }

    private static void page(PrintStream out, UserEmailRotationMaintenance.Page page) {
        out.println("count=" + page.count() + " hasMore=" + page.hasMore());
    }

    @FunctionalInterface
    interface MaintenanceFactory {
        UserEmailRotationMaintenance create(DataSource dataSource, UserEmailKeySet keys, EncryptionService encryption);
    }

    @FunctionalInterface
    private interface Operation {
        void execute(UserEmailRotationMaintenance maintenance, PrintStream out) throws SQLException;
    }

    private record Request(String schema, Operation operation) {
    }

    private record Settings(DataSource dataSource, UserEmailKeySet keys, EncryptionService encryption) {
    }
}
