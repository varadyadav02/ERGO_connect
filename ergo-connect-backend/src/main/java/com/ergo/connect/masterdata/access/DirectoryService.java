package com.ergo.connect.masterdata.access;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.ergo.connect.common.exception.ApiException;
import com.ergo.connect.common.security.CompanyType;
import com.ergo.connect.common.security.CurrentUser;
import com.ergo.connect.common.security.Role;
import com.ergo.connect.masterdata.api.Directory;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

@Service
@Transactional(readOnly = true)
class DirectoryService implements Directory {

	private final CompanyRepository companies;

	private final UserRepository users;

	private final CompanyService companyService;

	private final JdbcTemplate jdbc;

	private final EntityManager entityManager;

	DirectoryService(CompanyRepository companies, UserRepository users, CompanyService companyService, JdbcTemplate jdbc,
			EntityManager entityManager) {
		this.companies = companies;
		this.users = users;
		this.companyService = companyService;
		this.jdbc = jdbc;
		this.entityManager = entityManager;
	}

	@Override
	@Transactional(propagation = Propagation.MANDATORY)
	public void requireOpenForNewWork(Collection<Long> companyIds) {
		List<Long> ids = companyIds.stream().filter(Objects::nonNull).distinct().sorted().toList();
		if (ids.isEmpty()) {
			return;
		}
		// every row, not just the suspended ones: a suspension decided now must wait for this transaction (in id order)
		List<Map<String, Object>> rows = jdbc.queryForList("SELECT company_id, company_name, status FROM companies WHERE company_id IN ("
				+ String.join(",", Collections.nCopies(ids.size(), "?")) + ") ORDER BY company_id FOR SHARE", ids.toArray());
		List<Map<String, Object>> suspended = rows.stream()
			.filter(r -> CompanyStatus.SUSPENDED.name().equals(r.get("status")))
			.toList();
		if (suspended.isEmpty()) {
			return;
		}
		CurrentUser me = CurrentUser.get();
		if (me.companyType() == CompanyType.ERGO) {
			throw ApiException.conflict(suspended.stream().map(r -> (String) r.get("company_name")).collect(Collectors.joining(", "))
					+ (suspended.size() == 1 ? " is" : " are") + " suspended: nothing new can start until ERGO Management lifts the suspension");
		}
		if (suspended.stream().anyMatch(r -> ((Number) r.get("company_id")).longValue() == me.companyId())) {
			throw ApiException.conflict("Your company is suspended: nothing new can be started until ERGO lifts the suspension. "
					+ "ERGO can tell you more.");
		}
		throw ApiException.conflict("This cannot be started right now. ERGO can tell you more."); // never names a supplier
	}

	@Override
	public boolean companyVisibleToCaller(long id) {
		return companyService.visibleToCaller(id);
	}

	@Override
	public Optional<CompanyRef> company(long id) {
		return companies.findById(id).map(DirectoryService::ref);
	}

	@Override
	@Transactional
	public String rfqPrefix(long companyId) {
		Company company = companies.findById(companyId).orElseThrow();
		if (company.rfqPrefix != null) {
			return company.rfqPrefix;
		}
		// Security review M2 (slice 5): two first RFQs at once would both derive and store it, and one would fail on the
		// row's version. The first locks the row and writes it now; the other waits, re-reads it and uses it. The refresh
		// drops unsaved changes to this company: call it before the transaction edits the company (re-review, Low).
		entityManager.refresh(company, LockModeType.PESSIMISTIC_WRITE);
		String prefix = ensureRfqPrefix(companies, company);
		entityManager.flush();
		return prefix;
	}

	/**
	 * The prefix of this customer's RFQ numbers: the one ERGO set, else initials of its name ("International
	 * Consortium" -> IC), at most four. A derived prefix is stored on the (already saved) company and made unique (a
	 * digit is added when another company already has it), so two customers never share a number series. Static so that
	 * CompanyService, which this service depends on, can fill it at registration.
	 */
	static String ensureRfqPrefix(CompanyRepository companies, Company c) {
		if (c.rfqPrefix != null) {
			return c.rfqPrefix;
		}
		companies.lockRfqPrefixChoice(); // the lookups below then see a prefix another company just took
		StringBuilder initials = new StringBuilder();
		for (String word : c.name.split("[^\\p{L}\\p{N}]+")) {
			String letter = word.isEmpty() ? "" : word.substring(0, 1).toUpperCase().replaceAll("[^A-Z0-9]", "");
			initials.append(letter);
		}
		String base = initials.length() > 4 ? initials.substring(0, 4) : initials.toString();
		if (base.length() < 2) {
			base = "RFQ";
		}
		String prefix = base;
		for (int n = 2; n <= 99 && companies.findByRfqPrefix(prefix).isPresent(); n++) {
			prefix = base + n;
		}
		if (companies.findByRfqPrefix(prefix).isPresent()) {
			// 99 other companies share these initials: the company's own id is unique by construction
			prefix = "C" + Long.toString(c.id, 36).toUpperCase();
		}
		c.rfqPrefix = prefix;
		return prefix;
	}

	@Override
	public Set<Long> companyIdsByName(String fragment) {
		return companies.findByNameContainingIgnoreCase(fragment).stream().map(c -> c.id).collect(Collectors.toSet());
	}

	@Override
	public Map<Long, CompanyRef> companies(Collection<Long> ids) {
		return companies.findByIdIn(ids).stream().map(DirectoryService::ref)
			.collect(Collectors.toMap(CompanyRef::id, Function.identity()));
	}

	@Override
	public Map<Long, UserRef> users(Collection<Long> ids) {
		return users.findByIdIn(ids).stream()
			.map(u -> new UserRef(u.id, u.firstName + " " + u.lastName, u.companyId))
			.collect(Collectors.toMap(UserRef::id, Function.identity()));
	}

	@Override
	public java.util.List<UserRef> activeUsersOfType(com.ergo.connect.common.security.CompanyType type) {
		return users.findActiveByCompanyType(type).stream()
			.map(u -> new UserRef(u.id, u.firstName + " " + u.lastName, u.companyId))
			.toList();
	}

	@Override
	public Map<Long, UserRef> activeUsers(Collection<Long> ids) {
		return users.findByIdIn(ids).stream()
			.filter(u -> u.active)
			.collect(Collectors.toMap(u -> u.id, u -> new UserRef(u.id, u.firstName + " " + u.lastName, u.companyId)));
	}

	@Override
	public Map<Long, Set<com.ergo.connect.common.security.Role>> rolesOf(Collection<Long> userIds) {
		return users.findWithRolesByIdIn(userIds).stream().collect(Collectors.toMap(u -> u.id, u -> Set.copyOf(u.roles)));
	}

	@Override
	public java.util.List<UserRef> activeUsersOf(long companyId) {
		return users.findByCompanyIdAndActiveTrueOrderByFirstNameAscLastNameAsc(companyId).stream()
			.map(u -> new UserRef(u.id, u.firstName + " " + u.lastName, u.companyId))
			.toList();
	}

	@Override
	public Set<Long> accountsOf(long userId) {
		return users.findById(userId).map(user -> Set.copyOf(user.accountIds)).orElse(Set.of());
	}

	@Override
	public int pendingCompanyApprovalsCount() {
		// ERGO Management alone approves companies (client question 11)
		if (CurrentUser.get().role() != Role.ERGO_MANAGEMENT) {
			return 0;
		}
		return (int) companies.countReviewable(CurrentUser.get().userId());
	}

	private static CompanyRef ref(Company c) {
		return new CompanyRef(c.id, c.code, c.name, c.type, c.status == CompanyStatus.ACTIVE,
				c.status == CompanyStatus.SUSPENDED);
	}

}
