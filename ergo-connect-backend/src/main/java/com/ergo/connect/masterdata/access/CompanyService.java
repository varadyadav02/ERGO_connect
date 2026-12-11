package com.ergo.connect.masterdata.access;

import static com.ergo.connect.masterdata.access.CompanyStatus.ACTIVE;
import static com.ergo.connect.masterdata.access.CompanyStatus.DRAFT;
import static com.ergo.connect.masterdata.access.CompanyStatus.INACTIVE;
import static com.ergo.connect.masterdata.access.CompanyStatus.INFO_REQUESTED;
import static com.ergo.connect.masterdata.access.CompanyStatus.PENDING_APPROVAL;
import static com.ergo.connect.masterdata.access.CompanyStatus.REJECTED;

import java.time.Year;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.ergo.connect.common.audit.AuditLogService;
import com.ergo.connect.common.event.NotificationKind;
import com.ergo.connect.common.event.Notifier;
import com.ergo.connect.common.event.Recipients;
import com.ergo.connect.common.event.SuspensionEffects;
import com.ergo.connect.common.event.SuspensionEffects.Impact;
import com.ergo.connect.common.exception.ApiException;
import com.ergo.connect.common.security.CompanyType;
import com.ergo.connect.common.security.CurrentUser;
import com.ergo.connect.common.security.Role;
import com.ergo.connect.common.validation.Blank;
import com.ergo.connect.masterdata.access.CompanyDtos.CompanyAction;
import com.ergo.connect.masterdata.access.CompanyDtos.CompanyProfile;
import com.ergo.connect.masterdata.access.CompanyDtos.CompanyRequest;
import com.ergo.connect.masterdata.access.CompanyDtos.CompanyResponse;
import com.ergo.connect.masterdata.access.CompanyDtos.CompanyView;
import com.ergo.connect.masterdata.access.CompanyDtos.ErgoCompanyResponse;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

/**
 * Customer and supplier management (SRS §10.2, §10.3) with the client's registration decisions (ARCHITECTURE.md §8,
 * 2026-11-23): every new company starts as a DRAFT that an ERGO editor sends for approval once the minimum
 * information is in; ERGO Management alone approves, rejects or asks for more information; ERGO KAMs see only their
 * assigned customers, and customers and suppliers maintain their own basic profile. Every rule below is used both to
 * enforce an action and to list it in the response's {@code actions}, so the UI can never offer what the server
 * refuses.
 */
@Service
@Transactional
public class CompanyService {

	/** Statuses ERGO Quality works with: a company still being registered or reviewed is not one (client 2026-10-21). */
	private static final Set<CompanyStatus> QUALITY_VISIBLE = EnumSet.of(ACTIVE, INACTIVE, CompanyStatus.SUSPENDED);

	/** Who sees a company's audit reports or assessments (ERGO Quality: suppliers only). */
	private static final Set<Role> ASSESSMENT_VIEWERS = EnumSet.of(Role.ERGO_ADMIN, Role.ERGO_MANAGEMENT, Role.ERGO_RFQ,
			Role.ERGO_KAM, Role.ERGO_QUALITY);

	/** The roles that register companies (client questions 4-6). */
	static final Set<Role> REGISTERING = EnumSet.of(Role.ERGO_ADMIN, Role.ERGO_RFQ, Role.ERGO_KAM);

	/** A registration can be sent for approval from these. */
	private static final Set<CompanyStatus> SENDABLE = EnumSet.of(DRAFT, INFO_REQUESTED, REJECTED);

	private final CompanyRepository companies;

	private final UserRepository users;

	private final AuditLogService audit;

	private final Notifier notifier;

	private final CompanyRegistrationGaps registrationGaps;

	private final EntityManager entityManager;

	private final SuspensionEffects suspensionEffects;

	/** {@code suspensionEffects} is lazy: the quotation module behind it reaches master data through the Directory. */
	CompanyService(CompanyRepository companies, UserRepository users, AuditLogService audit, Notifier notifier,
			CompanyRegistrationGaps registrationGaps, EntityManager entityManager,
			@Lazy SuspensionEffects suspensionEffects) {
		this.companies = companies;
		this.users = users;
		this.audit = audit;
		this.notifier = notifier;
		this.registrationGaps = registrationGaps;
		this.entityManager = entityManager;
		this.suspensionEffects = suspensionEffects;
	}

	/**
	 * The companies the caller may see, optionally narrowed. {@code type} and {@code status} only narrow what record
	 * scope already allows; the approved supplier list is {@code type=SUPPLIER&status=ACTIVE}.
	 */
	@Transactional(readOnly = true)
	public List<CompanyView> list(CompanyType type, CompanyStatus status) {
		CurrentUser me = CurrentUser.get();
		List<Company> visible = switch (me.role()) {
			// ERGO_QUALITY also creates/tags inspections directly against customers/suppliers with no backing
			// NPD/OFP record (Quality's own INCOMING/FINAL/IN_PROCESS inspection types, security review F2,
			// ARCHITECTURE.md §8) - it needs the same unrestricted company picker ERGO_RFQ gets, not the
			// record-scoped "only companies on my own records" reading originally given to every ERGO functional
			// role here. ERGO_NPD/ERGO_OFP are left as they were (List.of()): unlike Quality, neither module lets
			// its own ERGO role freely tag an arbitrary company onto a record - flagged, not silently widened too.
			case ERGO_ADMIN, ERGO_MANAGEMENT, ERGO_RFQ -> companies.findAllByOrderByNameAsc();
			// Quality only picks companies it can work with (client 2026-10-21)
			case ERGO_QUALITY -> companies.findAllByOrderByNameAsc()
				.stream()
				.filter(CompanyService::qualitySees)
				.toList();
			case ERGO_KAM -> companies.findByIdInOrderByNameAsc(accounts(me));
			// SRS "RV": the companies on their own NPD / OFP records
			case ERGO_NPD, ERGO_OFP -> List.of();
			default -> companies.findById(me.companyId()).stream().toList(); // customers and suppliers: their own
		};
		List<Company> shown = visible.stream()
			.filter(company -> type == null || company.type == type)
			.filter(company -> status == null || company.status == status)
			.toList();
		Map<Long, List<String>> gaps = me.companyType() == CompanyType.ERGO ? registrationGaps.of(shown) : Map.of();
		return shown.stream().map(company -> toView(company, me, gaps)).toList();
	}

	@Transactional(readOnly = true)
	public CompanyView get(long id) {
		CurrentUser me = CurrentUser.get();
		return toView(visible(me, id), me);
	}

	/** Non-throwing record-scope probe for other modules (notification delivery runs it as the recipient). */
	@Transactional(readOnly = true)
	public boolean visibleToCaller(long id) {
		try {
			visible(CurrentUser.get(), id);
			return true;
		}
		catch (ApiException e) {
			return false;
		}
	}

	/**
	 * Every new company starts as a DRAFT, whoever adds it (client question 10: also a customer the ERGO Admin adds),
	 * and gets the next automatic number (question 27). Nobody is notified until it is sent for approval.
	 */
	public CompanyView create(CompanyRequest request) {
		CurrentUser me = CurrentUser.get();
		if (request.type() == CompanyType.ERGO) {
			throw ApiException.unprocessable("The ERGO company is created at system setup and cannot be added here");
		}
		if (me.role() == Role.ERGO_KAM && request.type() != CompanyType.CUSTOMER) {
			throw ApiException.forbidden("Key Account Managers can add customers only");
		}
		Company company = new Company();
		company.code = nextCode(request.type());
		company.type = request.type();
		company.status = DRAFT;
		company.createdByUserId = me.userId();
		company.registeredByUserId = me.userId();
		apply(company, request.profile(), me);
		companies.save(company);
		fillRfqPrefix(company, me);
		if (me.role() == Role.ERGO_KAM) { // otherwise the KAM could not see what they just added
			User kam = users.findById(me.userId()).orElseThrow();
			kam.accountIds.add(company.id);
			audit.record(User.class, kam.id, "ACCOUNT_ASSIGNED", "accounts", null, String.valueOf(company.id));
		}
		return toView(company, me);
	}

	public CompanyView update(long id, CompanyProfile profile) {
		CurrentUser me = CurrentUser.get();
		Company company = visible(me, id);
		requireEditable(me, company);
		Map<String, String> filled = requiredDetails(company);
		apply(company, profile, me);
		// a company may correct its own details (confirmation C3), not take away what is required of it
		if (me.companyType() != CompanyType.ERGO) {
			Map<String, String> after = requiredDetails(company);
			List<String> emptied = filled.keySet()
				.stream()
				.filter(detail -> !blank(filled.get(detail)) && blank(after.get(detail)))
				.toList();
			if (!emptied.isEmpty()) {
				throw ApiException.unprocessable("These are required and cannot be left empty: " + String.join(", ", emptied));
			}
		}
		fillRfqPrefix(company, me);
		return toView(company, me);
	}

	/** Layer 2 of every change to a company, its contacts included: the edit right, and nothing while it waits. */
	void requireEditable(CurrentUser me, Company company) {
		if (!canEdit(me, company)) {
			throw ApiException.forbidden("You cannot edit this company");
		}
		// Management decides on exactly what was sent: no changes while it waits (security review L1)
		if (company.status == PENDING_APPROVAL) {
			throw ApiException.conflict("The company is waiting for ERGO Management's decision and cannot be changed now");
		}
	}

	/**
	 * Something kept beside the company row changed (contacts, registration): moves its version now, so a send for
	 * approval, a decision or a save made on the old state cannot pass over it, and the response carries the new one.
	 */
	void touch(Company company) {
		entityManager.lock(company, LockModeType.PESSIMISTIC_FORCE_INCREMENT);
	}

	boolean editableNow(CurrentUser me, Company company) {
		return canEdit(me, company) && company.status != PENDING_APPROVAL;
	}

	/**
	 * A draft, a company sent back for more information or a rejected one goes (again) to ERGO Management, once the
	 * minimum information is filled in (client questions 15 and 16).
	 */
	public CompanyView sendForApproval(long id) {
		CurrentUser me = CurrentUser.get();
		Company company = visible(me, id);
		if (!SENDABLE.contains(company.status) || !canSend(me, company)) {
			throw ApiException.conflict(
					"Only a draft, a company sent back for more information or a rejected one can be sent for approval, "
							+ "by someone in ERGO who can edit it");
		}
		List<String> missing = shown(missing(company), me, company);
		if (!missing.isEmpty()) {
			throw ApiException.unprocessable("Fill in before sending for approval: " + String.join(", ", missing));
		}
		company.status = PENDING_APPROVAL;
		company.submittedByUserId = me.userId();
		notifier.send(NotificationKind.COMPANY_APPROVAL_REQUESTED, "company", company.id, company.name,
				company.type.name().toLowerCase(), Recipients.ergo(Role.ERGO_MANAGEMENT));
		return toView(company, me);
	}

	public CompanyView approve(long id, String comment) {
		return review(id, comment, ACTIVE);
	}

	public CompanyView reject(long id, String comment) {
		if (Blank.is(comment)) {
			throw ApiException.unprocessable("A comment is required to reject a company");
		}
		return review(id, comment, REJECTED);
	}

	/** Management sends the company back to the person who registered it with a question (client question 13). */
	public CompanyView requestInfo(long id, String comment) {
		if (Blank.is(comment)) {
			throw ApiException.unprocessable("Write what information is needed");
		}
		return review(id, comment, INFO_REQUESTED);
	}

	/** ERGO Admin only (enforced on the controller). Users of an inactive company can no longer sign in. */
	public CompanyView setActive(long id, boolean active) {
		CurrentUser me = CurrentUser.get();
		Company company = visible(me, id);
		if (company.type == CompanyType.ERGO) {
			throw ApiException.unprocessable("The ERGO company cannot be deactivated");
		}
		if (company.status != (active ? INACTIVE : ACTIVE)) {
			throw ApiException.conflict(active ? "Only inactive companies can be activated"
					: "Only active companies can be deactivated");
		}
		company.status = active ? ACTIVE : INACTIVE;
		return toView(company, me);
	}

	/**
	 * ERGO Management suspends an approved company with a reason (client question 18): its users still sign in and what
	 * is running goes on (decision D8); nothing new starts with it (D7, {@link DirectoryService#requireOpenForNewWork}).
	 * Its unfinished RFQs and quotations stop, in the same transaction ({@link SuspensionEffects}, 18a-c, D5, D6).
	 * Never in a "Login as" session (the filter refuses the path too).
	 */
	public CompanyView suspend(long id, String reason) {
		return suspension(id, reason, ACTIVE, CompanyStatus.SUSPENDED);
	}

	/** What suspending the company would stop now, for Management's confirmation; changes nothing. */
	public Impact suspensionImpact(long id) {
		CurrentUser me = CurrentUser.get();
		Company company = visible(me, id);
		if (!canSuspend(me, company)) {
			throw ApiException.forbidden("Only ERGO Management suspends a company");
		}
		if (company.status != ACTIVE) {
			throw ApiException.conflict("Only an approved, active company can be suspended");
		}
		return suspensionEffects.preview(company.id, company.type);
	}

	public CompanyView liftSuspension(long id, String reason) {
		return suspension(id, reason, CompanyStatus.SUSPENDED, ACTIVE);
	}

	private CompanyView suspension(long id, String reason, CompanyStatus from, CompanyStatus to) {
		CurrentUser me = CurrentUser.get();
		Company company = visible(me, id);
		if (company.type == CompanyType.ERGO) {
			throw ApiException.unprocessable("The ERGO company cannot be suspended");
		}
		if (!canSuspend(me, company)) {
			throw ApiException.forbidden("Only ERGO Management suspends a company or lifts a suspension");
		}
		if (company.status != from) {
			throw ApiException.conflict(to == ACTIVE ? "The company is not suspended"
					: "Only an approved, active company can be suspended");
		}
		String why = Blank.cleanLines(reason);
		audit.reason(why); // stored with the status change: who, when, old and new status
		company.status = to;
		company.suspensionReason = to == ACTIVE ? null : why;
		String detail = company.type.name().toLowerCase();
		if (to == CompanyStatus.SUSPENDED) {
			// written now: the status change keeps Management's reason (the effects bind their own), and the company row
			// is locked before running work is looked at, so new work started meanwhile is either seen or refused
			entityManager.flush();
			detail += ": " + summary(suspensionEffects.apply(company.id, company.type));
		}
		NotificationKind kind = to == ACTIVE ? NotificationKind.COMPANY_SUSPENSION_LIFTED : NotificationKind.COMPANY_SUSPENDED;
		// one key for both notices: someone holding Quality and another of these roles hears it once, with the counts
		String once = "suspension:" + java.util.UUID.randomUUID();
		notifier.sendOnce(kind, "company", company.id, company.name, detail,
				Recipients.ergo(Role.ERGO_ADMIN, Role.ERGO_MANAGEMENT, Role.ERGO_RFQ, Role.ERGO_KAM), once);
		// Quality works with the company too (D8) but has no RFQ or quotation access: told without the counts
		notifier.sendOnce(kind, "company", company.id, company.name, company.type.name().toLowerCase(),
				Recipients.ergo(Role.ERGO_QUALITY), once);
		return toView(company, me);
	}

	/** ERGO's one line on what a suspension stopped. */
	private static String summary(Impact impact) {
		List<String> parts = new ArrayList<>();
		count(parts, impact.rfqsCancelled(), "RFQ cancelled", "RFQs cancelled");
		count(parts, impact.rfqsEndedApproved(), "RFQ ended as approved", "RFQs ended as approved");
		count(parts, impact.quotationsWithdrawn(), "quotation withdrawn", "quotations withdrawn");
		count(parts, impact.supplierQuotesTakenBack(), "supplier quote taken back", "supplier quotes taken back");
		return parts.isEmpty() ? "no RFQ or quotation was running" : String.join(", ", parts);
	}

	private static void count(List<String> parts, int n, String one, String many) {
		if (n > 0) {
			parts.add(n + " " + (n == 1 ? one : many));
		}
	}

	private static boolean canSuspend(CurrentUser me, Company company) {
		return me.role() == Role.ERGO_MANAGEMENT && !me.impersonated() && company.type != CompanyType.ERGO;
	}

	private CompanyView review(long id, String comment, CompanyStatus outcome) {
		CurrentUser me = CurrentUser.get();
		Company company = visible(me, id);
		if (company.status != PENDING_APPROVAL) {
			throw ApiException.conflict("Only companies pending approval can be reviewed");
		}
		if (!canReview(me, company)) {
			throw ApiException.unprocessable(
					"You cannot review a company you registered, sent for approval or entered financial information for yourself");
		}
		// the required list also at the approval door (decision D9): one pending from before a rule existed has gaps
		List<String> missing = outcome == ACTIVE ? missing(company) : List.of();
		if (!missing.isEmpty()) {
			throw ApiException.unprocessable("The company cannot be approved while this is missing: "
					+ String.join(", ", missing) + ". Use Ask for info to send it back.");
		}
		String trimmed = Blank.is(comment) ? null : comment.trim();
		if (trimmed != null) {
			audit.reason(trimmed); // stored with the status change: approver, time, old + new status, comment
		}
		company.status = outcome;
		company.reviewComment = trimmed;
		if (company.createdByUserId != null) {
			String decision = switch (outcome) {
				case ACTIVE -> "approved";
				case REJECTED -> "rejected";
				default -> "sent back for more information";
			};
			notifier.send(NotificationKind.COMPANY_APPROVAL_DECIDED, "company", company.id, company.name, decision,
					Recipients.users(Set.of(company.createdByUserId)));
		}
		return toView(company, me);
	}

	/**
	 * Quality works with approved companies, and with every supplier still being registered or reviewed because it adds
	 * their audit reports before approval (client question 6). Customers in registration stay hidden from it.
	 */
	private static boolean qualitySees(Company c) {
		return QUALITY_VISIBLE.contains(c.status) || c.type == CompanyType.SUPPLIER;
	}

	/** Record scope for this package's other services (CompanyAssessmentService): 404 when out of scope. */
	Company scoped(CurrentUser me, long id) {
		return visible(me, id);
	}

	/**
	 * What a company still lacks of the information the client requires (questions 14 and 15, follow-up items 1-13
	 * and 20-40): enforced when it is sent for approval and again when it is approved.
	 */
	private List<String> missing(Company c) {
		return missing(c, registrationGaps.of(List.of(c)));
	}

	private static List<String> shown(List<String> missing, CurrentUser me, Company c) {
		return canViewFinancial(me, c) ? missing : CompanyRegistrationGaps.withoutFinancialDetail(missing);
	}

	private static List<String> missing(Company c, Map<Long, List<String>> gaps) {
		List<String> missing = new ArrayList<>();
		if (c.businessType == null) {
			missing.add("business type");
		}
		if (blank(c.country)) {
			missing.add("country");
		}
		if (blank(c.addressLine1) || blank(c.city) || blank(c.state) || blank(c.postalCode)) {
			missing.add("registered address (street, city, state, postal code)");
		}
		if (blank(c.taxId)) {
			missing.add("registration or tax number");
		}
		if (c.type == CompanyType.CUSTOMER && blank(c.rfqPrefix)) { // only a draft from before it was filled automatically
			missing.add("RFQ prefix");
		}
		if (blank(c.primaryContactName) || blank(c.primaryContactJobTitle) || blank(c.primaryContactEmail)
				|| blank(c.primaryContactPhone)) {
			missing.add("main contact (name, job title, email, phone)");
		}
		missing.addAll(Objects.requireNonNull(gaps.get(c.id), "no gaps read for the company")); // never reads as complete
		return missing;
	}

	/** The required details typed into the profile, each under the name a refusal gives it. */
	private static Map<String, String> requiredDetails(Company c) {
		Map<String, String> details = new LinkedHashMap<>();
		details.put("business type", c.businessType == null ? null : c.businessType.name());
		details.put("country", c.country);
		details.put("street", c.addressLine1);
		details.put("city", c.city);
		details.put("state", c.state);
		details.put("postal code", c.postalCode);
		details.put("registration or tax number", c.taxId);
		details.put("main contact name", c.primaryContactName);
		details.put("main contact job title", c.primaryContactJobTitle);
		details.put("main contact email", c.primaryContactEmail);
		details.put("main contact phone", c.primaryContactPhone);
		return details;
	}

	private static boolean blank(String value) {
		return Blank.is(value);
	}

	/** CUS-00001 / SUP-00001; skips a number some older company already uses as its typed-in code. */
	private String nextCode(CompanyType type) {
		String code;
		do {
			code = type == CompanyType.CUSTOMER ? "CUS-%05d".formatted(companies.nextCustomerNumber())
					: "SUP-%05d".formatted(companies.nextSupplierNumber());
		}
		while (companies.existsByCodeIgnoreCase(code));
		return code;
	}

	/** Record scope (SRS §10.2/§10.3 view column): out-of-scope companies do not exist for the caller. */
	private Company visible(CurrentUser me, long id) {
		boolean inScope = switch (me.role()) {
			case ERGO_ADMIN, ERGO_MANAGEMENT, ERGO_RFQ, ERGO_QUALITY -> true; // ERGO_QUALITY: see list() above (F2)
			case ERGO_KAM -> accounts(me).contains(id);
			case ERGO_NPD, ERGO_OFP -> false;
			default -> id == me.companyId();
		};
		return (inScope ? companies.findById(id) : Optional.<Company>empty())
			.filter(c -> me.role() != Role.ERGO_QUALITY || qualitySees(c))
			.orElseThrow(() -> ApiException.notFound("Company"));
	}

	/** SRS §10.2/§10.3 edit column. Visibility is checked first, which already limits KAMs and external users. */
	private static boolean canEdit(CurrentUser me, Company company) {
		return switch (me.role()) {
			case ERGO_ADMIN -> true;
			case ERGO_RFQ -> company.type != CompanyType.ERGO;
			case ERGO_KAM -> company.type == CompanyType.CUSTOMER;
			case CUSTOMER_RFQ, CUSTOMER_KAM, CUSTOMER_MANAGEMENT, SUPPLIER_RFQ, SUPPLIER_KAM -> true;
			default -> false;
		};
	}

	/** Sending for approval: anyone in ERGO who may edit the company (who registers it, client questions 4-6). */
	private static boolean canSend(CurrentUser me, Company company) {
		return me.companyType() == CompanyType.ERGO && canEdit(me, company);
	}

	/**
	 * Approve / reject / ask for more information: ERGO Management alone (client question 11), never by the person who
	 * registered the company or sent it for approval (one user may hold both ERGO RFQ and ERGO Management).
	 */
	private boolean canReview(CurrentUser me, Company company) {
		return me.role() == Role.ERGO_MANAGEMENT && !Objects.equals(company.createdByUserId, me.userId())
				&& !Objects.equals(company.submittedByUserId, me.userId())
				&& !companies.enteredFinancial(company.id, me.userId());
	}

	/**
	 * Financial information (confirmation C1): ERGO Management, and the person who registered the company while working
	 * in a role that registers companies. Never in a "Login as" session: an ERGO Admin would see through it what C1 keeps
	 * from them. Record scope is checked first.
	 */
	static boolean canViewFinancial(CurrentUser me, Company c) {
		return canViewAssessments(me, c) && !me.impersonated() && (me.role() == Role.ERGO_MANAGEMENT
				|| REGISTERING.contains(me.role()) && Objects.equals(c.registeredByUserId, me.userId()));
	}

	/** The edit right alone, without the lock of a pending company. */
	boolean mayEdit(CurrentUser me, Company company) {
		return canEdit(me, company);
	}

	/** Audit reports and assessments: ERGO-internal (question 9); ERGO Quality for suppliers only. Scope checked first. */
	static boolean canViewAssessments(CurrentUser me, Company c) {
		return me.companyType() == CompanyType.ERGO && ASSESSMENT_VIEWERS.contains(me.role()) && c.type != CompanyType.ERGO
				&& (me.role() != Role.ERGO_QUALITY || c.type == CompanyType.SUPPLIER);
	}

	/** ERGO Admin adds accounts to any approved company; ERGO RFQ only to an approved supplier. */
	private static boolean canAddUser(CurrentUser me, Company company) {
		return company.status == ACTIVE && (me.role() == Role.ERGO_ADMIN
				|| (me.role() == Role.ERGO_RFQ && company.type == CompanyType.SUPPLIER));
	}

	private Set<Long> accounts(CurrentUser me) {
		return users.findById(me.userId()).map(user -> Set.copyOf(user.accountIds)).orElse(Set.of());
	}

	private void apply(Company company, CompanyProfile profile, CurrentUser me) {
		if (profile.yearEstablished() != null && profile.yearEstablished() > Year.now().getValue()) {
			throw ApiException.unprocessable("The year established cannot be in the future");
		}
		// The RFQ prefix shapes ERGO's RFQ numbers, so only ERGO sets it; a customer's own edit leaves it as it is. Left
		// empty it stays as it is too: it is required of a customer, and clearing it would restart its number series.
		String prefix = profile.rfqPrefix();
		if (me.companyType() == CompanyType.ERGO && prefix != null) {
			if (companies.findByRfqPrefix(prefix).filter(other -> !other.id.equals(company.id)).isPresent()) {
				throw ApiException.conflict("Another company already uses the RFQ prefix " + prefix);
			}
			company.rfqPrefix = prefix;
		}
		company.name = Blank.clean(profile.name());
		company.addressLine1 = Blank.clean(profile.addressLine1());
		company.addressLine2 = Blank.clean(profile.addressLine2());
		company.city = Blank.clean(profile.city());
		company.state = Blank.clean(profile.state());
		company.country = Blank.clean(profile.country());
		company.postalCode = Blank.clean(profile.postalCode());
		company.taxId = Blank.clean(profile.taxId());
		company.website = Blank.clean(profile.website());
		company.primaryContactName = Blank.clean(profile.primaryContactName());
		company.primaryContactEmail = Blank.clean(profile.primaryContactEmail());
		company.primaryContactPhone = Blank.clean(profile.primaryContactPhone());
		company.primaryContactJobTitle = Blank.clean(profile.primaryContactJobTitle());
		company.shortName = Blank.clean(profile.shortName());
		company.businessType = profile.businessType();
		company.yearEstablished = profile.yearEstablished();
		company.employeeCount = profile.employeeCount();
		company.industries = Blank.clean(profile.industries());
	}

	/** A customer ERGO saves always ends up with an RFQ prefix (client item 11, decision D4). Call after save. */
	private void fillRfqPrefix(Company company, CurrentUser me) {
		if (company.type == CompanyType.CUSTOMER && me.companyType() == CompanyType.ERGO) {
			DirectoryService.ensureRfqPrefix(companies, company);
		}
	}

	/** The audience decides the shape (CLAUDE.md: separate DTOs per audience, chosen by company type, not by role). */
	private CompanyView toView(Company c, CurrentUser me) {
		return toView(c, me, me.companyType() == CompanyType.ERGO ? registrationGaps.of(List.of(c)) : Map.of());
	}

	private CompanyView toView(Company c, CurrentUser me, Map<Long, List<String>> gaps) {
		Set<CompanyAction> actions = EnumSet.noneOf(CompanyAction.class);
		if (canEdit(me, c) && c.status != PENDING_APPROVAL) {
			actions.add(CompanyAction.EDIT);
		}
		if (SENDABLE.contains(c.status) && canSend(me, c)) {
			actions.add(CompanyAction.SEND_FOR_APPROVAL);
		}
		// what is missing says something about the ERGO-internal tabs, so only who may see those is told
		List<String> missing = canViewAssessments(me, c) ? shown(missing(c, gaps), me, c) : List.of();
		if (c.status == PENDING_APPROVAL && canReview(me, c)) {
			if (missing.isEmpty()) {
				actions.add(CompanyAction.APPROVE);
			}
			actions.add(CompanyAction.REJECT);
			actions.add(CompanyAction.REQUEST_INFO);
		}
		if (canAddUser(me, c)) {
			actions.add(CompanyAction.ADD_USER);
		}
		if (canViewAssessments(me, c)) {
			actions.add(CompanyAction.VIEW_ASSESSMENTS);
		}
		if (canViewFinancial(me, c)) {
			actions.add(CompanyAction.VIEW_FINANCIAL);
		}
		if (canSuspend(me, c)) {
			if (c.status == ACTIVE) {
				actions.add(CompanyAction.SUSPEND);
			}
			if (c.status == CompanyStatus.SUSPENDED) {
				actions.add(CompanyAction.LIFT_SUSPENSION);
			}
		}
		if (me.role() == Role.ERGO_ADMIN && c.type != CompanyType.ERGO) {
			if (c.status == ACTIVE) {
				actions.add(CompanyAction.DEACTIVATE);
			}
			if (c.status == INACTIVE) {
				actions.add(CompanyAction.ACTIVATE);
			}
		}
		CompanyProfile profile = new CompanyProfile(c.name, c.addressLine1, c.addressLine2, c.city, c.state, c.country,
				c.postalCode, c.taxId, c.website, c.primaryContactName, c.primaryContactEmail, c.primaryContactPhone,
				c.rfqPrefix, c.shortName, c.businessType, c.yearEstablished, c.employeeCount, c.industries,
				c.primaryContactJobTitle);
		if (me.companyType() != CompanyType.ERGO) {
			return new CompanyResponse(c.id, c.code, c.type, c.status, profile, actions);
		}
		// Management's comment: always to Management; to the ERGO people who must act on it only while the company is
		// sent back or rejected (an approval comment can be an internal judgement, security review L2)
		boolean commentShown = me.role() == Role.ERGO_MANAGEMENT
				|| ((c.status == INFO_REQUESTED || c.status == REJECTED) && canSend(me, c));
		return new ErgoCompanyResponse(c.id, c.code, c.type, c.status, profile, actions,
				commentShown ? c.reviewComment : null, missing, c.suspensionReason);
	}

}
