package com.mannschaft.app.common.authzpatrol;

import com.mannschaft.app.common.authzpatrol.PatrolEngine.ScopeKind;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Tenant;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.UrlSpec;
import com.mannschaft.app.common.authzpatrol.PatrolResourceIds.Holder;
import jakarta.persistence.EntityManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * 巡回の準備段階で、テナント A・B に実在資源を作り、台帳（{@link PatrolSandbox}）へ記録する（戦役 CMP-261216-0851 第2段、AC-9・AC-11）。
 *
 * <h2>作り方</h2>
 * <ul>
 *   <li>種別ごと・保持者（チーム・組織・本人）ごと・テナント（A・B）ごとに、<b>別の新しいトランザクション</b>で作る。1 つの種別が失敗しても
 *       試験データ全体（利用者・チーム）の作成を巻き込まない。</li>
 *   <li>作った行は、コミットの後すぐ {@link PatrolSandbox#recordRow}／{@link PatrolSandbox#registerOwned} に記録する
 *       （後始末と状態比較（AC-5）の対象になる）。</li>
 *   <li><b>作れなかった種別は静かに飛ばさない</b>（AC-11）: {@link #unsupported()} に理由つきで残り、報告（{@code unsupported} 行）に出る。</li>
 * </ul>
 */
final class PatrolResources implements PatrolResourceIds {

    /** 資源の持ち主テナント。A=巡回の主テナント、B=別テナント、D=公開ページ専用の公開テナント（PUBLIC 区分の行だけが使う。契約表 §5.4）。 */
    enum Side {A, B, D}

    /** 作った行の台帳への記録口（本物は {@link PatrolSandbox}。対照試験は偽物を渡す）。 */
    interface Recorder {
        void recordRow(String table, String idColumn, Object id);

        void registerOwned(String table, String where);

        void recordTeam(long id);

        void recordOrg(long id);
    }

    /** 作った資源 1 件。{@code values} は {@code id}・{@code slug} など、パス変数に入れる値。 */
    record Made(Map<String, String> values, long author) {
        static Made ofId(Object id, long author) {
            return new Made(Map.of("id", String.valueOf(id)), author);
        }

        static Made of(Map<String, String> values, long author) {
            return new Made(Map.copyOf(values), author);
        }

        String id() {
            return values.get("id");
        }
    }

    /** 種別の作り手。{@link Context} から親の資源を引き、行を {@link Context#recordLong}・{@link Context#recordUuid} に記録する。 */
    @FunctionalInterface
    interface Creator {
        Made create(Context c) throws Exception;
    }

    /** 種別・保持者・作り手・作るテナント（既定は A と B。公開テナント D の資源は別に指定する）。 */
    record Spec(PatrolResourceKind kind, Set<Holder> holders, Creator creator, Set<Side> sides) {
        Spec(PatrolResourceKind kind, Set<Holder> holders, Creator creator) {
            this(kind, holders, creator, EnumSet.of(Side.A, Side.B));
        }
    }

    /** 1 回の作成の文脈。 */
    static final class Context {
        final EntityManager em;
        final AuthzMatrixPatrolBase.Fixture fixture;
        final Side side;
        final Holder holder;
        private final PatrolResources owner;
        private final List<Runnable> afterCommit = new ArrayList<>();
        private final Recorder sandbox;

        Context(EntityManager em, AuthzMatrixPatrolBase.Fixture fixture, Side side, Holder holder, PatrolResources owner,
                Recorder sandbox) {
            this.em = em;
            this.fixture = fixture;
            this.side = side;
            this.holder = holder;
            this.owner = owner;
            this.sandbox = sandbox;
        }

        /** この側の管理者（作成者）。公開テナント D は所属者を持たないので、A の管理者名義で作る。 */
        long admin() {
            return side == Side.B ? fixture.otherAdmin() : fixture.admin();
        }

        long teamId() {
            return switch (side) {
                case A -> fixture.teamA();
                case B -> fixture.teamB();
                case D -> owner.publicTeam;
            };
        }

        long orgId() {
            return switch (side) {
                case A -> fixture.orgA();
                case B -> fixture.orgB();
                case D -> owner.publicOrg;
            };
        }

        /** 保持者がチーム・組織のときのスコープ ID。個人（USER）は作成者の利用者 ID。 */
        long scopeId() {
            return switch (holder) {
                case TEAM -> teamId();
                case ORG -> orgId();
                case USER -> admin();
            };
        }

        /** {@code scope_type} 列の値（TEAM／ORGANIZATION）。個人は null。 */
        String scopeTypeName() {
            return switch (holder) {
                case TEAM -> "TEAM";
                case ORG -> "ORGANIZATION";
                case USER -> null;
            };
        }

        /** 同じ保持者・同じ側の、先に作った別の種別の資源（親）。無ければ例外（この種別は「親が未作成」で未対応になる）。 */
        Made parent(PatrolResourceKind kind) {
            Made m = owner.made.get(new Key(kind, holder, side));
            if (m == null) {
                throw new IllegalStateException("親の資源 " + kind + " を作れていない");
            }
            return m;
        }

        /** 数値主キーの行を記録する（コミットの後に台帳へ）。 */
        void recordLong(String table, Object id) {
            afterCommit.add(() -> sandbox.recordRow(table, "id", id));
        }

        /** UUID 主キー（BINARY(16)）の行を記録する（コミットの後に台帳へ）。 */
        void recordUuid(String table, UUID id) {
            afterCommit.add(() -> owner.registerUuid(table, id));
        }

        /** 一意な slug。 */
        String slug(String prefix) {
            return PatrolIds.JVM.slug(prefix);
        }
    }

    private record Key(PatrolResourceKind kind, Holder holder, Side side) {
    }

    /** 公開テナント D（作れていなければ 0）。 */
    private long publicTeam;
    private long publicOrg;
    private String publicTeamSlug;
    private String publicOrgSlug;
    private String publicFailure = "";
    private final Map<Key, Made> made = new LinkedHashMap<>();
    /** 種別 → 作れなかった理由（保持者・側ごとの先頭の例外）。 */
    private final Map<PatrolResourceKind, String> unsupported = new TreeMap<>();
    private final Map<String, List<String>> uuidOwned = new LinkedHashMap<>();
    private final List<Spec> specs;
    private final Recorder sandbox;
    private final TransactionTemplate tx;
    private final EntityManager em;
    private final AuthzMatrixPatrolBase.Fixture fixture;

    private PatrolResources(List<Spec> specs, Recorder sandbox, TransactionTemplate tx, EntityManager em,
                            AuthzMatrixPatrolBase.Fixture fixture) {
        this.specs = specs;
        this.sandbox = sandbox;
        this.tx = tx;
        this.em = em;
        this.fixture = fixture;
    }

    /** 既定の種別（{@link PatrolResourceBuilders}）で、テナント A・B に資源を作る。 */
    static PatrolResources create(EntityManager em, PlatformTransactionManager tm, AuthzMatrixPatrolBase.Fixture f,
                                  PatrolSandbox sb) {
        return create(em, tm, f, recorderOf(sb), PatrolResourceBuilders.all());
    }

    static Recorder recorderOf(PatrolSandbox sb) {
        return new Recorder() {
            @Override
            public void recordRow(String table, String idColumn, Object id) {
                sb.recordRow(table, idColumn, id);
            }

            @Override
            public void registerOwned(String table, String where) {
                sb.registerOwned(table, where);
            }

            @Override
            public void recordTeam(long id) {
                sb.recordTeam(id);
            }

            @Override
            public void recordOrg(long id) {
                sb.recordOrg(id);
            }
        };
    }

    /** 種別の一覧を指定して作る（作れない種別が「未対応」に出ることの対照試験が、わざと失敗する作り手を渡す）。 */
    static PatrolResources create(EntityManager em, PlatformTransactionManager tm, AuthzMatrixPatrolBase.Fixture f,
                                  Recorder sb, List<Spec> specs) {
        TransactionTemplate tx = new TransactionTemplate(tm);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        PatrolResources r = new PatrolResources(specs, sb, tx, em, f);
        boolean needsPublic = specs.stream().anyMatch(sp -> sp.sides().contains(Side.D));
        boolean publicReady = !needsPublic || r.createPublicTenant();
        for (Spec spec : specs) {
            for (Side side : spec.sides()) {
                for (Holder holder : spec.holders()) {
                    if (side == Side.D && !publicReady) {
                        r.unsupported.putIfAbsent(spec.kind(), "公開テナント D を作れていない: " + r.publicFailure);
                        continue;
                    }
                    r.build(spec, side, holder);
                }
            }
        }
        return r;
    }

    /**
     * 公開ページ専用の公開テナント D（チーム・組織。PUBLIC・ACTIVE）を作る。A・B・C は非公開のまま（公開範囲による素通しを巡回の違反に混ぜない）。
     * 作った識別子は作る前に台帳へ記録する。
     */
    private boolean createPublicTenant() {
        try {
            long[] ids = tx.execute(status -> {
                long maxId = ((Number) em.createNativeQuery(
                        "SELECT GREATEST((SELECT COALESCE(MAX(id), 0) FROM teams), (SELECT COALESCE(MAX(id), 0) FROM organizations))")
                        .getSingleResult()).longValue();
                long base = PatrolIds.JVM.allocate("tenants", maxId, 0, 2);
                return new long[]{base, base + 1};
            });
            publicTeam = ids[0];
            publicOrg = ids[1];
            publicTeamSlug = PatrolIds.JVM.slug("azp-pub-t");
            publicOrgSlug = PatrolIds.JVM.slug("azp-pub-o");
            sandbox.recordTeam(publicTeam);
            sandbox.recordOrg(publicOrg);
            tx.executeWithoutResult(status -> {
                PatrolFixtures.insertTeam(em, publicTeam, "巡回 公開チーム", publicTeamSlug);
                PatrolFixtures.insertOrg(em, publicOrg, "巡回 公開組織", publicOrgSlug);
                em.createNativeQuery("UPDATE teams SET visibility = 'PUBLIC', public_events_enabled = TRUE, timeline_posts_public = TRUE "
                        + "WHERE id = :id").setParameter("id", publicTeam).executeUpdate();
                em.createNativeQuery("UPDATE organizations SET visibility = 'PUBLIC', timeline_posts_public = TRUE WHERE id = :id")
                        .setParameter("id", publicOrg).executeUpdate();
            });
            // 管理者の行は、試験データを作っている外側のトランザクション（未コミット）の行なので、内側の別トランザクションからは更新できない
            // （行ロックの待ちになる）。外側のトランザクションで更新する
            em.createNativeQuery("UPDATE users SET public_profile_enabled = TRUE WHERE id = :id")
                    .setParameter("id", fixture.admin()).executeUpdate();
            return true;
        } catch (RuntimeException e) {
            publicFailure = describe(e);
            publicTeam = 0;
            publicOrg = 0;
            return false;
        }
    }

    /** 公開テナント D があるか。 */
    boolean hasPublicTenant() {
        return publicTeam != 0;
    }

    /** 公開テナント D のスコープ値（チームか組織か、slug か数値 ID か）。 */
    String publicScope(ScopeKind kind, boolean slug) {
        return kind == ScopeKind.TEAM ? (slug ? publicTeamSlug : String.valueOf(publicTeam))
                : (slug ? publicOrgSlug : String.valueOf(publicOrg));
    }

    private Made run(Spec spec, Context c) {
        Made m = tx.execute(status -> {
            try {
                return spec.creator().create(c);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        if (m == null) {
            throw new IllegalStateException("作り手が資源を返さなかった");
        }
        c.afterCommit.forEach(Runnable::run);
        return m;
    }

    private void build(Spec spec, Side side, Holder holder) {
        Context c = new Context(em, fixture, side, holder, this, sandbox);
        try {
            made.put(new Key(spec.kind(), holder, side), run(spec, c));
        } catch (RuntimeException e) {
            unsupported.putIfAbsent(spec.kind(), holder + "/" + side + ": " + describe(e));
        }
    }

    private static String describe(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String msg = String.valueOf(root.getMessage()).replaceAll("\\s+", " ");
        return root.getClass().getSimpleName() + ": " + (msg.length() > 160 ? msg.substring(0, 160) : msg);
    }

    private void registerUuid(String table, UUID id) {
        List<String> conds = uuidOwned.computeIfAbsent(table, k -> new ArrayList<>());
        conds.add("id = UUID_TO_BIN('" + id + "')");
        sandbox.registerOwned(table, String.join(" OR ", conds));
    }

    /** 作れなかった種別（理由つき）。報告の {@code unsupported} 行になる。 */
    Map<PatrolResourceKind, String> unsupported() {
        return Map.copyOf(unsupported);
    }

    /** 作れた資源の数（種別 → 作った数）。報告用。 */
    Map<PatrolResourceKind, Integer> madeCounts() {
        Map<PatrolResourceKind, Integer> m = new EnumMap<>(PatrolResourceKind.class);
        for (Key k : made.keySet()) {
            m.merge(k.kind(), 1, Integer::sum);
        }
        return m;
    }

    /** 指定の種別を、この組が作れた（少なくとも 1 件）か。 */
    boolean supports(PatrolResourceKind kind) {
        return made.keySet().stream().anyMatch(k -> k.kind() == kind);
    }

    // ---- PatrolResourceIds ----------------------------------------------

    @Override
    public Optional<String> id(PatrolResourceKind kind, Holder holder, Tenant tenant) {
        return field(kind, holder, tenant, "id");
    }

    /** 値の取り出し（{@code id}・{@code slug} など）。 */
    Optional<String> field(PatrolResourceKind kind, Holder holder, Tenant tenant, String name) {
        return field(kind, holder, tenant, name, Side.A);
    }

    Optional<String> field(PatrolResourceKind kind, Holder holder, Tenant tenant, String name, Side side) {
        if (tenant == Tenant.MISSING) {
            return Optional.of(missingValue(kind, name));
        }
        // テナント B（別テナント。子資源の越境 AC-13 の親スコープ側）は B の資源
        Made m = made.get(new Key(kind, holder, tenant == Tenant.B ? Side.B : side));
        return m == null ? Optional.empty() : Optional.ofNullable(m.values().get(name));
    }

    @Override
    public long authorOf(PatrolResourceKind kind, Holder holder) {
        Made m = made.get(new Key(kind, holder, Side.A));
        return m == null ? -1 : m.author();
    }

    @Override
    public Optional<String> valueFor(PatrolRow row, String varName, String prevSegment, UrlSpec spec) {
        return PatrolResourceValues.valueFor(this, row, varName, prevSegment, spec);
    }

    /** 公開テナント D を使わず、A・B の（非公開の）資源から引く（子資源の存在秘匿 AC-12・13 用）。 */
    Optional<String> privateValueFor(PatrolRow row, String varName, String prevSegment, UrlSpec spec) {
        return PatrolResourceValues.valueFor(this, row, varName, prevSegment, spec, false);
    }

    @Override
    public Optional<String> freshId(PatrolResourceKind kind, Holder holder) {
        for (Spec s : specs) {
            if (s.kind() == kind && s.holders().contains(holder)) {
                try {
                    return Optional.of(run(s, new Context(em, fixture, Side.A, holder, this, sandbox)).id());
                } catch (RuntimeException e) {
                    return Optional.empty();
                }
            }
        }
        return Optional.empty();
    }

    /** 存在しない値（形は種別に合わせる）。 */
    static String missingValue(PatrolResourceKind kind, String field) {
        if ("slug".equals(field)) {
            return "azp-no-such-slug";
        }
        if ("token".equals(field)) {
            return "azp-patrol";
        }
        return switch (kind.shape()) {
            case LONG -> "999999999";
            case UUID -> "00000000-0000-7000-8000-00000000a330";
            case TOKEN -> "azp-patrol";
        };
    }
}
