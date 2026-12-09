/*
 * Licensed under MIT (https://github.com/ligoj/ligoj/blob/master/LICENSE)
 */
package org.ligoj.app.plugin.id.resource;

import jakarta.transaction.Transactional;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.UriInfo;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.text.WordUtils;
import org.apache.cxf.jaxrs.impl.UriInfoImpl;
import org.apache.cxf.message.Message;
import org.apache.cxf.message.MessageImpl;
import org.ligoj.app.api.Normalizer;
import org.ligoj.app.iam.*;
import org.ligoj.app.iam.dao.DelegateOrgRepository;
import org.ligoj.app.iam.model.DelegateOrg;
import org.ligoj.app.iam.model.DelegateType;
import org.ligoj.app.plugin.id.DnUtils;
import org.ligoj.app.plugin.id.dao.PasswordResetAuditRepository;
import org.ligoj.app.plugin.id.model.PasswordResetAudit;
import org.ligoj.bootstrap.core.json.PaginationJson;
import org.ligoj.bootstrap.core.json.TableItem;
import org.ligoj.bootstrap.core.json.datatable.DataTableAttributes;
import org.ligoj.app.resource.node.ParameterValueResource;
import org.ligoj.bootstrap.core.validation.ValidationJsonException;
import org.ligoj.bootstrap.resource.system.configuration.ConfigurationResource;
import org.ligoj.bootstrap.core.crypto.CryptoHelper;
import org.ligoj.bootstrap.dao.system.SystemConfigurationRepository;
import org.ligoj.bootstrap.model.system.SystemConfiguration;
import org.ligoj.bootstrap.resource.system.session.ISessionSettingsProvider;
import org.ligoj.bootstrap.resource.system.session.SessionSettings;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.context.ApplicationContext;
import org.springframework.data.domain.Page;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.*;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * User resource.
 */
@Path(IdentityResource.SERVICE_URL + "/user")
@Service
@Produces(MediaType.APPLICATION_JSON)
@Slf4j
@Transactional
public class UserOrgResource extends AbstractOrgResource implements ISessionSettingsProvider {

	/**
	 * Message key for read only resource : no "write" right.
	 */
	private static final String READ_ONLY = "read-only";

	/**
	 * Prefix of a custom attribute name.
	 */
	private static final String CUSTOM_ATTRIBUTES = "customAttributes.";

	private static final String FIRST_NAME = "firstName";

	private static final String LAST_NAME = "lastName";

	/**
	 * Name of "group" attribute.
	 */
	private static final String GROUP = "group";

	/**
	 * The primary business key
	 */
	public static final String USER_KEY = "id";

	@Autowired
	private DelegateOrgRepository delegateRepository;
	@Autowired
	private ConfigurationResource configuration;

	@Autowired
	private ParameterValueResource pvResource;

	@Autowired
	private SystemConfigurationRepository configurationRepository;

	@Autowired
	private CryptoHelper cryptoHelper;

	@Autowired
	private PasswordResetAuditRepository passwordResetRepository;

	@Autowired
	private PaginationJson paginationJson;

	@Autowired
	protected CompanyResource companyResource;

	@Autowired
	protected GroupResource groupResource;

	@Autowired
	protected ApplicationContext applicationContext;

	@Autowired
	protected CacheManager cacheManager;

	/**
	 * Ordered columns.
	 */
	private static final Map<String, String> ORDERED_COLUMNS = new HashMap<>();

	static {
		ORDERED_COLUMNS.put(USER_KEY, USER_KEY);
		ORDERED_COLUMNS.put(FIRST_NAME, FIRST_NAME);
		ORDERED_COLUMNS.put(LAST_NAME, LAST_NAME);
		ORDERED_COLUMNS.put("mails", "mail");
		ORDERED_COLUMNS.put(SimpleUser.COMPANY_ALIAS, SimpleUser.COMPANY_ALIAS);
	}

	/**
	 * Configuration key of the attribute displayed as the user's visual identifier in the UI (table headers,
	 * implicit sort). Accepted values: {@code id} (default), {@code firstName}, {@code lastName}, {@code mail}
	 * (first one), and {@code customAttributes.<property>} looked up in {@link SimpleUser#getCustomAttributes()}.
	 */
	public static final String CONF_VISUAL_ID_NAME = "service:id:visual-id-name";

	/**
	 * Configuration key of the static (non-localizable) label displayed for the visual identifier column. When
	 * undefined, the UI localizes the {@link #CONF_VISUAL_ID_NAME} value instead.
	 */
	public static final String CONF_VISUAL_ID_LABEL = "service:id:visual-id-label";

	/**
	 * Session data key forwarding the custom attribute names declared by the primary identity provider, comma
	 * separated, so the user edition form can edit them.
	 */
	public static final String CONF_CUSTOM_ATTRIBUTES = "service:id:custom-attributes";

	/**
	 * Sort key accepted by {@link #findAll} and mapped to the configured visual identifier property.
	 */
	public static final String VISUAL_ID_COLUMN = "visual-id";

	/**
	 * Resolve the repository sort property of the configured visual identifier: {@code id} (default and fallback
	 * of unaccepted values), {@code firstName}, {@code lastName}, {@code mail} or a
	 * {@code customAttributes.<property>} pass-through the repositories understand.
	 *
	 * @return The sort property behind the {@code visual-id} column.
	 */
	String getVisualIdProperty() {
		return Objects.requireNonNullElse(resolveVisualIdName(configuration.get(CONF_VISUAL_ID_NAME, USER_KEY)), USER_KEY);
	}

	/**
	 * Last visual identifier value a warning was logged for, to log it once.
	 */
	private volatile String warnedVisualId;

	/**
	 * The accepted visual identifier name, or <code>null</code> when the value means the login: unset, unaccepted,
	 * or a custom attribute the identity provider does not declare. The custom attribute must be named exactly as
	 * declared (case-sensitive), the lookups being exact: a case mismatch is logged once and ignored.
	 *
	 * @param raw The configured value.
	 * @return The accepted name, or <code>null</code> for the login.
	 */
	String resolveVisualIdName(final String raw) {
		final var name = StringUtils.trimToNull(raw);
		if (name == null) {
			return null;
		}
		if (FIRST_NAME.equals(name) || LAST_NAME.equals(name) || "mail".equals(name)) {
			return name;
		}
		if (!name.startsWith(CUSTOM_ATTRIBUTES)) {
			return null;
		}
		final var attribute = name.substring(CUSTOM_ATTRIBUTES.length());
		final String[] declared;
		try {
			declared = getUserRepository().getCustomAttributes();
		} catch (final RuntimeException _) {
			// No provider to check against
			return name;
		}
		if (ArrayUtils.isEmpty(declared) || ArrayUtils.contains(declared, attribute)) {
			return name;
		}
		if (!name.equals(warnedVisualId)) {
			warnedVisualId = name;
			log.warn("{} is '{}' but the identity provider declares the custom attributes {} (case-sensitive): the login is used as visual identifier",
					CONF_VISUAL_ID_NAME, name, Arrays.toString(declared));
		}
		return null;
	}

	/**
	 * The ordered columns extended with the dynamic {@code visual-id} mapping.
	 *
	 * @return A new map, {@link #ORDERED_COLUMNS} plus the resolved {@code visual-id} property.
	 */
	Map<String, String> getOrderedColumns() {
		final var columns = new HashMap<>(ORDERED_COLUMNS);
		columns.put(VISUAL_ID_COLUMN, getVisualIdProperty());
		return columns;
	}

	/**
	 * Return users matching the given criteria. The visible groups, trees and companies are checked. The returned
	 * groups of each user depends on the groups the user can see. The result is not secured : it contains DN.
	 *
	 * @param company The optional company name to match.
	 * @param group   The optional group name to match.
	 * @return All matched unsorted users.
	 */
	public List<UserOrg> findAllNotSecure(final String company, final String group) {
		final var visibleGroups = groupResource.getContainers();

		// Search the users
		final var message = new MessageImpl();
		message.put(Message.QUERY_STRING, DataTableAttributes.PAGE_LENGTH + "=10000000");
		return findAllNotSecure(visibleGroups, company, group, null, new UriInfoImpl(message)).getContent();
	}

	/**
	 * Return users matching the given criteria. The visible groups, trees and companies are checked. The returned
	 * groups of each user depends on the groups the user can see and are in normalized CN form. The result is not
	 * secured, it contains DN.
	 *
	 * @param visibleGroups The visible groups by the principal user.
	 * @param company       the optional company name to match. Will be normalized.
	 * @param group         the optional group name to match. May be <code>null</code>.
	 * @param criteria      the optional criteria to match.
	 * @param uriInfo       filter data.
	 * @return found users.
	 */
	private Page<UserOrg> findAllNotSecure(final Set<GroupOrg> visibleGroups, final String company, final String group, final String criteria, @Context final UriInfo uriInfo) {
		final var pageRequest = paginationJson.getPageRequest(uriInfo, getOrderedColumns());
		final var visibleCompanies = companyResource.getContainers().stream().map(CompanyOrg::getId).collect(Collectors.toSet());
		final var allGroups = getGroupRepository().findAll();

		// The companies to use
		final var filteredCompanies = computeFilteredCompanies(Normalizer.normalize(company), visibleCompanies);

		// The groups to use
		final var filteredGroups = group == null ? null : computeFilteredGroups(group, visibleGroups, allGroups);

		// Search the users
		return getUserRepository().findAll(filteredGroups, filteredCompanies, StringUtils.trimToNull(criteria), pageRequest);
	}

	/**
	 * Return users matching the given criteria. The visible groups, trees and companies are checked. The returned
	 * groups of each user depends on the groups the user can see/write, and are in CN form.
	 *
	 * @param company  the optional company name to match.
	 * @param group    the optional group name to match.
	 * @param criteria the optional criteria to match.
	 * @param uriInfo  filter data.
	 * @return found users.
	 */
	@GET
	public TableItem<UserOrgVo> findAll(@QueryParam(SimpleUser.COMPANY_ALIAS) final String company, @QueryParam(GROUP) final String group, @QueryParam(DataTableAttributes.SEARCH) final String criteria, @Context final UriInfo uriInfo) {
		final var visibleGroups = groupResource.getContainers();
		final var writableGroups = groupResource.getContainersForWrite();
		final var writableCompanies = companyResource.getContainersForWrite();
		final var writableCompaniesIds = writableCompanies.stream().map(CompanyOrg::getId).collect(Collectors.toSet());

		// Search the users
		final var findAll = findAllNotSecure(visibleGroups, company, group, criteria, uriInfo);

		// Apply pagination and secure the users data
		final var result = paginationJson.applyPagination(uriInfo, findAll, rawUserOrg -> {

			final var securedUserOrg = new UserOrgVo();
			rawUserOrg.copy(securedUserOrg);
			securedUserOrg.setCanWrite(writableCompaniesIds.contains(rawUserOrg.getCompany()));
			securedUserOrg.setCanWriteGroups(!writableGroups.isEmpty());

			// Show only the groups that are also visible to current user
			securedUserOrg.setGroups(visibleGroups.stream().filter(mGroup -> rawUserOrg.getGroups().contains(mGroup.getId())).map(mGroup -> {
				final var vo = new GroupVo();
				vo.setCanWrite(writableGroups.contains(mGroup));
				vo.setName(mGroup.getName());
				return vo;
			}).toList());
			return securedUserOrg;
		});

		// Forward custom attributes definition
		result.setExtensions(Map.of("customAttributes", getUserRepository().getCustomAttributes()));

		return result;
	}

	/**
	 * Return an intersection of given set of visible companies and the optional requested company.
	 */
	private Set<String> computeFilteredCompanies(final String requestedCompany, final Collection<String> visibleCompanies) {
		// Restrict access to visible companies
		final Set<String> filteredCompanies;
		if (StringUtils.isBlank(requestedCompany)) {
			// No requested company, use all of them
			filteredCompanies = new HashSet<>(visibleCompanies);
		} else if (visibleCompanies.contains(requestedCompany)) {
			// Requested company is visible, return it
			filteredCompanies = Collections.singleton(requestedCompany);
		} else {
			// Requested company does not exist, result would be an empty list
			filteredCompanies = Collections.emptySet();
		}

		return filteredCompanies;
	}

	/**
	 * Computed visible groups.
	 */
	private List<GroupOrg> computeFilteredGroups(final String group, final Set<GroupOrg> visibleGroups, final Map<String, GroupOrg> allGroups) {
		// Restrict access to delegated groups
		return Optional.ofNullable(allGroups.get(Normalizer.normalize(group))).map(fg -> allGroups.values().stream().filter(visibleGroups::contains)
				// Filter the group, including the children
				.filter(g -> DnUtils.equalsOrParentOf(fg.getDn(), g.getDn())).toList()).orElse(Collections.emptyList());
	}

	/**
	 * Return a specific user from his/her login. When user does not exist or is within a non-visible company, return a
	 * 404.
	 *
	 * @param user The user to find. A normalized form will be used for the search.
	 * @return found user. Never <code>null</code>.
	 */
	@GET
	@Path("{user:" + SimpleUser.USER_PATTERN + "}")
	public UserOrg findById(@PathParam("user") final String user) {
		final var rawUserOrg = getUserRepository().findByIdExpected(securityHelper.getLogin(), Normalizer.normalize(user));

		// Check if the user lock status without using cache
		getUserRepository().checkLockStatus(rawUserOrg);

		// User has been found, secure the object regarding the visible groups
		final var securedUserOrg = new UserOrg();
		rawUserOrg.copy(securedUserOrg);

		// Show only the groups of user that are also visible to current user
		final var visibleGroups = groupResource.getContainers();
		securedUserOrg.setGroups(visibleGroups.stream().filter(mGroup -> rawUserOrg.getGroups().contains(mGroup.getId())).sorted().map(GroupOrg::getName).toList());
		return securedUserOrg;
	}

	/**
	 * Add given user to a group.
	 *
	 * @param user  The user to add.
	 * @param group The group to update.
	 */
	@PUT
	@Path("{user}/group/{group}")
	public void addUserToGroup(@PathParam("user") final String user, @PathParam(GROUP) final String group) {
		updateGroupUser(user, Normalizer.normalize(group), Collection::add);
	}

	/**
	 * Remove given user from a group.
	 *
	 * @param user  The user to remove.
	 * @param group The group to update.
	 */
	@DELETE
	@Path("{user}/group/{group}")
	public void removeUserFromGroup(@PathParam("user") final String user, @PathParam(GROUP) final String group) {
		updateGroupUser(user, Normalizer.normalize(group), Collection::remove);
	}

	/**
	 * Performs an operation on a group for a user.
	 *
	 * @param user    The user to move.
	 * @param group   The group to update.
	 * @param updater The function to execute on computed groups regarding the given user: add or remove
	 */
	private void updateGroupUser(final String user, final String group, final BiPredicate<Collection<String>, String> updater) {

		// Get all delegates of current user
		final var delegates = delegateRepository.findAllByUser(securityHelper.getLogin());

		// Get the implied user
		final var userOrg = getUserRepository().findByIdExpected(user);

		// Check the implied group
		if (getGroupRepository().findById(securityHelper.getLogin(), group) == null) {
			throw new ValidationJsonException(GROUP, "not-exist", "0", GROUP, "1", group);
		}
		validateWriteGroup(group, delegates);

		// Compute the new groups
		final var newGroups = new HashSet<>(userOrg.getGroups());
		if (updater.test(newGroups, group)) {

			// Replace the user groups by the normalized groups including the
			// one we have just updated
			final var mergedGroups = mergeGroups(delegates, userOrg, newGroups);

			// Update membership
			getUserRepository().updateMembership(new ArrayList<>(mergedGroups), userOrg);

			// Invalidate user details
			log.debug("Invalidate user-details cache  for user {}", userOrg.getId());
			cacheManager.getCache("user-details").evict(userOrg.getId());

		}
	}

	/**
	 * Update the given user.
	 *
	 * @param user The user definition, and associated groups. Group changes  and user attributes changes are
	 *             checked.
	 * @return the update attributes and related changes. Currently only `groups` attributes is supported and contains only the
	 */
	@PUT
	public UserUpdateResult update(final UserOrgEditionVo user) {
		// Check the right on the company and the groups
		final var hasAttributeChange = validateChanges(securityHelper.getLogin(), user);

		// Check the user exists
		getUserRepository().findByIdExpected(user.getId());

		// Attributes locked after the creation cannot change
		checkReadOnlyAttributes(user, getUserRepository().findById(user.getId()));
		return saveOrUpdate(user, hasAttributeChange);
	}

	/**
	 * Create the given user.
	 *
	 * @param user  The user definition, and associated groups. Initial groups are checked.User definition is checked.
	 * @param quiet Flag to turn off the possible notification such as mail.
	 * @return The generated password if was expected in the user definition.
	 */
	public String create(final UserOrgEditionVo user, final boolean quiet) {
		// Check the right on the company and the groups
		validateChanges(securityHelper.getLogin(), user);

		// Check the user does not exist
		if (getUserRepository().findById(user.getId()) != null) {
			throw new ValidationJsonException(USER_KEY, "already-exist", "0", USER_KEY, "1", user.getId());
		}

		saveOrUpdate(user, quiet, true);
		return user.getGeneratedPassword();
	}

	/**
	 * Create the given user.
	 *
	 * @param user The user definition, and associated groups. Initial groups are checked.User definition is checked.
	 * @return The generated password if was expected in the user definition.
	 */
	@POST
	public String create(final UserOrgEditionVo user) {
		return create(user, false);
	}

	/**
	 * Validate the user changes regarding the current user's right, replace group names with the exact CN, and replace
	 * the company with a normalized one.<br>
	 * Rules where order is important:
	 * <ul>
	 * <li>At least one valid delegate must exist (valid or not against the involved user). If not, act as if the
	 * company does not exist.</li>
	 * <li>Involved company must exist</li>
	 * <li>Involved company must be visible by the principal user. If not, act if it does not exist, one</li>
	 * <li>Involved company must be writable by the principal user when there is one updated attribute. Otherwise,
	 * indicate the read-only state.</li>
	 * <li>Involved groups must exist</li>
	 * <li>Involved groups must be visible by the current user, if not, act as if it does not exist. So the user can
	 * only involve visible groups he/she. These groups are completed with the other invisible groups the user may
	 * already have.</li>
	 * <li>Involved changed groups must writable by the principal user. Otherwise, indicate the read-only state.</li>
	 * </ul>
	 */
	private boolean validateChanges(final String principal, final UserOrgEditionVo importEntry) {
		// First cleanup the entry
		normalize(importEntry);

		// Get all delegates of current user
		final var delegates = delegateRepository.findAllByUser(principal);

		// Get the stored data of the implied user
		final var userOrg = getUserRepository().findById(importEntry.getId());

		// Check the implied company and request changes
		final var cleanCompany = Normalizer.normalize(importEntry.getCompany());
		final var companyDn = getCompanyRepository().findByIdExpected(principal, cleanCompany).getDn();
		final var hasAttributeChange = hasAttributeChange(importEntry, userOrg);
		if (hasAttributeChange && !canWrite(delegates, companyDn, DelegateType.COMPANY)) {
			// Visible but without write access
			log.info("Attempt to create/update a read-only user '{}', company '{}'", importEntry.getId(), cleanCompany);
			throw new ValidationJsonException(SimpleUser.COMPANY_ALIAS, READ_ONLY, "0", SimpleUser.COMPANY_ALIAS, "1", importEntry.getCompany());
		}

		// Replace with the normalized company
		importEntry.setCompany(cleanCompany);

		// Check the groups : one group not writable implies entry creation to fail
		validateAndGroupsCN(userOrg, importEntry, delegates);

		// Replace the user groups by the normalized groups including the ones the user does not see
		if (userOrg != null) {
			// Check the company change
			if (!userOrg.getCompany().equals(importEntry.getCompany())) {
				// Check the user can be removed from the old company
				checkDeletionRight(importEntry.getId(), "move");
			}

			// Compute merged group identifiers
			importEntry.setGroups(new ArrayList<>(mergeGroups(delegates, userOrg, importEntry.getGroups())));
		}
		return hasAttributeChange;
	}

	/**
	 * Validate assigned groups, department and return corresponding group identifiers.
	 *
	 * @param userOrg     The user to update.
	 * @param importEntry The user raw values to update.
	 * @param delegates   The delegates (read/write) of the principal user.
	 */
	private void validateAndGroupsCN(final UserOrg userOrg, final UserOrgEditionVo importEntry, final List<DelegateOrg> delegates) {

		// First complete the groups with the implicit ones from department
		final var previous = Optional.ofNullable(userOrg).map(UserOrg::getDepartment).orElse(null);
		if (ObjectUtils.notEqual(previous, importEntry.getDepartment())) {
			Optional.ofNullable(toDepartmentGroup(previous)).map(GroupOrg::getId).ifPresent(importEntry.getGroups()::remove);
			Optional.ofNullable(toDepartmentGroup(importEntry.getDepartment())).map(GroupOrg::getId).ifPresent(importEntry.getGroups()::add);
		}
		validateAndGroupsCN(Optional.ofNullable(userOrg).map(UserOrg::getGroups).orElse(Collections.emptyList()), importEntry.getGroups(), delegates);
	}

	/**
	 * Validate assigned groups, and return corresponding group identifiers. The groups must be visible by the
	 * principal, and added/removed groups from the user must be writable by the principal.
	 *
	 * @param previousGroups The current user's groups used to validate the changes.
	 * @param desiredGroups  The groups the principal user has assigned to the user. In this list, there are some
	 *                       read-only groups previously assigned to this user. Only the changes are checked.
	 * @param delegates      The delegates (read/write) of the principal user.
	 */
	private void validateAndGroupsCN(final Collection<String> previousGroups, final Collection<String> desiredGroups, final List<DelegateOrg> delegates) {
		// Check visibility of the desired groups
		final var repository = getGroupRepository();
		desiredGroups.forEach(g -> repository.findByIdExpected(securityHelper.getLogin(), g));

		// Check the visible updated groups can be edited by the principal
		CollectionUtils.disjunction(desiredGroups, previousGroups).forEach(g -> validateWriteGroup(g, delegates));
	}

	/**
	 * Validate a change of membership of given group by the principal user.
	 *
	 * @param updatedGroup The group the principal user is updating : add/remove a user. The visibility of this must
	 *                     have been previously checked.
	 * @param delegates    The delegates (read/write) of the principal user.
	 */
	private void validateWriteGroup(final String updatedGroup, final List<DelegateOrg> delegates) {

		// Check the visible updated groups can be edited by the principal
		Optional.ofNullable(getGroupRepository().findById(securityHelper.getLogin(), updatedGroup)).filter(g -> !canWrite(delegates, g.getDn(), DelegateType.GROUP)).ifPresent(g -> {
			throw new ValidationJsonException(GROUP, READ_ONLY, "0", GROUP, "1", g.getId());
		});
	}

	/**
	 * Merge user groups with this formula :
	 * <ul>
	 * <li>DG :Desired groups by current user, and to be set to the entry. These groups must have been previously
	 * checked regarding against the rights the current user has on these groups. So are visible for the principal
	 * user</li>
	 * <li>CG : Current groups of internal entry</li>
	 * <li>VG : Visible groups in CG</li>
	 * <li>WG : Writable groups in VG</li>
	 * <li>GG : Final groups of entry = CG-WG+DG</li>
	 * </ul>
	 *
	 * @param delegates the available delegates of current principal user.
	 * @param userOrg   The internal user entry to update.
	 * @param groups    The writable groups identifiers to be set to the user in addition of the non-visible or writable
	 *                  groups by the current principal user.
	 * @return the merged group identifiers to be set internally.
	 */
	private Collection<String> mergeGroups(final List<DelegateOrg> delegates, final UserOrg userOrg, final Collection<String> groups) {
		// Compute the groups merged groups
		final Collection<String> newGroups = new HashSet<>(userOrg.getGroups());
		newGroups.addAll(groups);
		final var repository = getGroupRepository();
		for (final var oldGroup : userOrg.getGroups()) {
			final var oldGroupDn = repository.findById(oldGroup).getDn();
			if (!groups.contains(oldGroup) && canWrite(delegates, oldGroupDn, DelegateType.GROUP)) {
				// This group is writable, so it has been explicitly removed by the current user
				newGroups.remove(oldGroup);
			}
		}
		return newGroups;
	}

	/**
	 * Normalize the entry : capitalize and trimming.
	 */
	private void normalize(final UserOrgEditionVo importEntry) {
		// Normalize the identifiers
		importEntry.setCompany(Normalizer.normalize(importEntry.getCompany()));
		importEntry.setId(StringUtils.trimToNull(Normalizer.normalize(importEntry.getId())));
		importEntry.setGroups(new ArrayList<>(Normalizer.normalize(importEntry.getGroups())));

		// Fix the names of user
		importEntry.setDepartment(StringUtils.trimToNull(importEntry.getDepartment()));
		importEntry.setLocalId(StringUtils.trimToNull(importEntry.getLocalId()));
		importEntry.setLastName(WordUtils.capitalizeFully(StringUtils.trimToNull(importEntry.getLastName())));
		importEntry.setFirstName(WordUtils.capitalizeFully(StringUtils.trimToNull(importEntry.getFirstName())));
	}

	private boolean canWrite(final List<DelegateOrg> delegates, final String dn, final DelegateType type) {
		return securityHelper.isAdmin() || delegates.stream().anyMatch(delegate -> canWrite(delegate, dn, type));
	}

	protected boolean canWrite(final DelegateOrg delegate, final String dn, final DelegateType type) {
		return (delegate.getType() == type || delegate.getType() == DelegateType.TREE) && delegate.isCanWrite() && DnUtils.equalsOrParentOf(delegate.getDn(), dn);
	}

	/**
	 * Convert a map to a comparable string with sorted keys.
	 */
	String mapToString(Map<String, String> map) {
		if (map == null) {
			return "";
		}
		return map.entrySet().stream().sorted(Map.Entry.comparingByKey()).map(Object::toString).collect(Collectors.joining());
	}

	/**
	 * Indicates the two user details have attribute differences.
	 */
	boolean hasAttributeChange(final UserOrgEditionVo importEntry, final UserOrg userOrg) {
		return hasAttributeChange(importEntry, userOrg == null, "new")
				|| hasAttributeChange(importEntry, userOrg, SimpleUser::getFirstName, SimpleUser::getLastName, SimpleUser::getCompany, SimpleUser::getLocalId, SimpleUser::getDepartment)
				|| hasAttributeChange(importEntry, !mapToString(importEntry.getCustomAttributes()).equals(mapToString(userOrg.getCustomAttributes())), "customAttributes")
				|| hasAttributeChange(importEntry, hasMailChange(importEntry, userOrg), "mail");
	}

	/**
	 * Attribute names locked after the creation, from the {@link IdentityResource#PARAMETER_READ_ONLY_ATTRIBUTES}
	 * parameter of the primary identity node.
	 *
	 * @return The attribute names, never <code>null</code>.
	 */
	List<String> getReadOnlyAttributes() {
		try {
			final var node = iamProvider[0].getConfiguration().getNode();
			if (node == null) {
				return List.of();
			}
			final var value = pvResource.getNodeParameters(node).get(IdentityResource.PARAMETER_READ_ONLY_ATTRIBUTES);
			return Arrays.asList(StringUtils.split(StringUtils.defaultString(value), ", "));
		} catch (final RuntimeException re) {
			log.debug("Read-only attributes are not available from the primary identity node", re);
			return List.of();
		}
	}

	/**
	 * Refuse an update changing an attribute locked after the creation.
	 *
	 * @param entry  The update payload.
	 * @param stored The stored user, <code>null</code> when unknown (nothing to compare).
	 */
	void checkReadOnlyAttributes(final UserOrgEditionVo entry, final UserOrg stored) {
		if (stored == null) {
			return;
		}
		for (final var attribute : getReadOnlyAttributes()) {
			final boolean changed = switch (attribute) {
				case FIRST_NAME -> differs(entry.getFirstName(), stored.getFirstName());
				case LAST_NAME -> differs(entry.getLastName(), stored.getLastName());
				case "company" -> differs(entry.getCompany(), stored.getCompany());
				case "department" -> differs(entry.getDepartment(), stored.getDepartment());
				case "localId" -> differs(entry.getLocalId(), stored.getLocalId());
				case "mail" -> hasMailChange(entry, stored);
				default -> attribute.startsWith(CUSTOM_ATTRIBUTES) && entry.getCustomAttributes() != null
						&& differs(entry.getCustomAttributes().get(attribute.substring(CUSTOM_ATTRIBUTES.length())),
								stored.getCustomAttributes() == null ? null : stored.getCustomAttributes().get(attribute.substring(CUSTOM_ATTRIBUTES.length())));
			};
			if (changed) {
				log.info("Update of {} refused: attribute {} is read-only after the creation", entry.getId(), attribute);
				throw new ValidationJsonException(attribute, READ_ONLY);
			}
		}
	}

	private static boolean differs(final String newValue, final String oldValue) {
		return !Objects.equals(StringUtils.trimToNull(newValue), StringUtils.trimToNull(oldValue));
	}

	/**
	 * The full list of mails (dialog) replaces the stored one: any difference is a change. The legacy single mail
	 * keeps its rule: a change unless it is already among the stored ones, so a missing mail clears them.
	 */
	private static boolean hasMailChange(final UserOrgEditionVo importEntry, final UserOrg userOrg) {
		if (importEntry.getMails() != null) {
			return !new HashSet<>(userOrg.getMails()).equals(new HashSet<>(importEntry.getEffectiveMails()));
		}
		return !userOrg.getMails().contains(importEntry.getMail());
	}

	private boolean hasAttributeChange(final SimpleUser importEntry, boolean hasChange, String source) {
		if (hasChange) {
			log.info("At least one change required for user {}, source: {}", importEntry.getId(), source);
		}
		return hasChange;
	}

	/**
	 * Indicate the two user details have attribute differences
	 */
	@SafeVarargs
	@SuppressWarnings("varargs")
	private boolean hasAttributeChange(final SimpleUser user1, final SimpleUser user2, final Function<SimpleUser, String>... equals) {
		final var predicateFalse = Arrays.stream(equals).filter(f -> !Strings.CI.equals(StringUtils.trimToNull(f.apply(user2)), StringUtils.trimToNull(f.apply(user1)))).findFirst().orElse(null);
		if (predicateFalse == null) {
			return false;
		}
		hasAttributeChange(user1, true, String.format("'%s' != '%s'", predicateFalse.apply(user1), predicateFalse.apply(user2)));
		return true;
	}

	/**
	 * Create the user is not exist and update the related groups and company.<br>
	 * The mail of the entry will replace the one of the repository if it does not contain any mail. If entry did
	 * not exist or, if there was no password (or a dummy one), it will be set to the one of import of a new generated
	 * password. <br>
	 * When mail or password is updated a mail is sent to the user with the account, and eventually the new
	 * password.<br>
	 * Groups of entry will be normalized.
	 *
	 * @param importEntry        The entry to save or to update.
	 * @param quiet              Flag to turn off the possible notification such as mail.
	 * @param hasAttributeChange When <code>false</code>, underlying user database will not be updated, only membership as needed.
	 * @return the updated attributes and related changes. Currently only `groups` attributes is supported and contains only the
	 */
	private UserUpdateResult saveOrUpdate(final UserOrgEditionVo importEntry, final boolean quiet, final boolean hasAttributeChange) {

		// Create as needed the user, groups will be proceeded after.
		final var repository = getUserRepository();
		var user = repository.findById(importEntry.getId());
		final var newUser = toUserOrg(importEntry);
		if (user == null) {
			// Create a new entry in repository
			log.info("{} will be created", newUser.getId());
			user = repository.create(newUser);

			// Set the password
			final var generatedPassword = updatePassword(newUser, quiet);
			if (importEntry.isReturnGeneratePassword()) {
				importEntry.setGeneratedPassword(generatedPassword);
			}
		} else if (hasAttributeChange) {
			updateUser(user, newUser, quiet);
		}

		// Update membership
		return repository.updateMembership(importEntry.getGroups(), user);
	}

	/**
	 * Create the user is not exist and update the related groups and company.<br>
	 * The mail of the entry will replace the one of the repository if it does not contain any mail. If entry did
	 * not exist or, if there was no password (or a dummy one), it will be set to the one of import of a new generated
	 * password. <br>
	 * When mail or password is updated a mail is sent to the user with the account, and eventually the new
	 * password.<br>
	 * Groups of entry will be normalized.
	 *
	 * @param importEntry        The entry to save or to update.
	 * @param hasAttributeChange When <code>false</code>, underlying user database will not be updated, only membership as needed.
	 * @return the update attributes and related changes. Currently only `groups` attributes is supported and contains only the
	 */
	public UserUpdateResult saveOrUpdate(final UserOrgEditionVo importEntry, final boolean hasAttributeChange) {
		return saveOrUpdate(importEntry, false, hasAttributeChange);
	}

	/**
	 * Update the attributes the given user. Groups are not managed there.
	 */
	private void updateUser(final UserOrg oldUser, final UserOrg newUser, final boolean quiet) {
		log.info("{} already exists", newUser.getId());

		// First update the DN
		newUser.setDn(getUserRepository().toDn(newUser));
		updateCompanyAsNeeded(oldUser, newUser);

		// Then, update the unsecured attributes : first name, etc.
		final var hadNoMail = oldUser.getMails().isEmpty();
		getUserRepository().updateUser(newUser);

		// Then update the mail and/or password
		if (newUser.getMails().isEmpty()) {
			// No mail, no notification
			log.info("{} already exists, but has no mail", newUser.getId());
		} else if (hadNoMail) {
			// Mail has been added, set a new password
			log.info("{} already exists, but a mail has been created", newUser.getId());
			updatePassword(newUser, quiet);
		} else if (!oldUser.isSecured()) {
			// Override the password
			log.info("{} had no password, a mail will be sent", newUser.getId());
			updatePassword(newUser, quiet);
		}

	}

	/**
	 * Convert the import format to the internal format.
	 *
	 * @param importEntry The raw imported user.
	 * @return The internal format of the user.
	 */
	private UserOrg toUserOrg(final UserOrgEditionVo importEntry) {
		final var user = new UserOrg();
		importEntry.copy(user);
		user.setGroups(new ArrayList<>());
		user.setMails(new ArrayList<>(importEntry.getEffectiveMails()));
		return user;
	}

	/**
	 * Delete a user.<br>
	 * Rules, order is important :
	 * <ul>
	 * <li>Only users managing the company of this user can perform the deletion, if not, act as if the user did not
	 * exist</li>
	 * <li>User must exist</li>
	 * </ul>
	 * Note : even if the user requesting this deletion has no right on the groups the involved user, this operation can
	 * be performed.
	 *
	 * @param user The user to delete. A normalized form of this parameter will be used for this operation.
	 */
	@DELETE
	@Path("{user}")
	public void delete(@PathParam("user") final String user) {
		// Check the user can be deleted
		final var userOrg = checkDeletionRight(user, "delete");

		// Hard deletion
		// Check the group : You can't delete a user if he is the last member
		// of a group
		final var allGroups = getGroupRepository().findAll();
		checkLastMemberInGroups(userOrg, allGroups);

		final var repository = getUserRepository();
		// Revoke all memberships of this user
		repository.updateMembership(new ArrayList<>(), userOrg);

		repository.delete(userOrg);
	}

	/**
	 * Disable a user. The user's password is cleared (empty) and a flag is added to tag this user as locked to prevent
	 * further password reset. Other properties are untouched.<br>
	 * Rules, order is important :
	 * <ul>
	 * <li>Only users managing the company of this user can perform the lock, if not, act as if the user did not
	 * exist</li>
	 * <li>User must exist</li>
	 * </ul>
	 * Note : even if the user requesting this operation has no right on the groups of the involved user, this operation
	 * can be performed.
	 *
	 * @param user The user to lock. A normalized form of this parameter will be used for this operation.
	 */
	@DELETE
	@Path("{user}/lock")
	public void lock(@PathParam("user") final String user) {
		getUserRepository().lock(securityHelper.getLogin(), checkDeletionRight(user, "lock"));
	}

	/**
	 * Isolate a user. The user is locked and also is moved to a different location from the user repository. This move
	 * ensures the tools lose sight of this user. Usually the target location is outside the scope/branch of users the other
	 * tools are watching.<br>
	 * All memberships are updated, the user's DN is changed, all groups must be updated. Rules, order is important :
	 * <ul>
	 * <li>Only users managing the company of this user can perform the disablement, if not, act as if the user did not
	 * exist</li>
	 * <li>User must exist</li>
	 * </ul>
	 * Note : even if the user requesting this operation has no right on the groups the involved user, this operation
	 * can be performed.
	 *
	 * @param user The user to move to isolate zone. A normalized form of this parameter will be used for this
	 *             operation.
	 */
	@DELETE
	@Path("{user}/isolate")
	public void isolate(@PathParam("user") final String user) {
		getUserRepository().isolate(securityHelper.getLogin(), checkDeletionRight(user, "isolate"));
	}

	/**
	 * Unlock a user.<br>
	 * Rules, order is important :
	 * <ul>
	 * <li>Only users managing the company of this user can perform the enablement, if not, act as if the user did not
	 * exist</li>
	 * <li>User must exist</li>
	 * </ul>
	 * Note : even if the user requesting this enablement has no right on the groups the involved user, this operation can
	 * be performed.
	 *
	 * @param user The user to unlock. A normalized form of this parameter will be used for this operation.
	 */
	@PUT
	@Path("{user}/unlock")
	public void unlock(@PathParam("user") final String user) {
		getUserRepository().unlock(checkDeletionRight(user, "unlock"));
	}

	/**
	 * Restore a user from the isolate zone to the old company.<br>
	 * Rules, order is important :
	 * <ul>
	 * <li>Only users managing the company of this user can perform the enablement, if not, act as if the user did not
	 * exist</li>
	 * <li>User must exist</li>
	 * </ul>
	 * Note : even if the user requesting this enablement has no right on the groups the involved user, this operation can
	 * be performed.
	 *
	 * @param user The user to restore. A normalized form of this parameter will be used for this operation.
	 */
	@PUT
	@Path("{user}/restore")
	public void restore(@PathParam("user") final String user) {
		getUserRepository().restore(checkDeletionRight(user, "restore"));
	}

	/**
	 * Reset a user password, send a mail to him and to the user (principal) requesting this action.<br>
	 * This action is audited when succeeded. Rules, order is important :
	 * <ul>
	 * <li>Only users managing the company of this user can perform the operation, if not, act as if the user did not
	 * exist</li>
	 * <li>Target user must exist</li>
	 * <li>Principal user must be an administrator</li>
	 * </ul>
	 * Note: This operation can be performed even if the principal has no right on the groups related to the involved
	 * user.
	 *
	 * @param uid The user identifier to restore. A normalized form of this parameter will be used for this operation.
	 * @return The generated password.
	 */
	@PUT
	@Path("{user}/reset")
	@ResponseBody
	@Produces(MediaType.TEXT_PLAIN)
	public String resetPassword(@PathParam("user") final String uid) {
		if (uid.equals(securityHelper.getLogin())) {
			// Self-service reset password
			final var user = getUserRepository().findByIdExpected(uid);
			return updatePassword(user, false);
		}

		// Administrative operation
		final var user = checkResetRight(uid);
		// Have to generate a new password
		return Optional.ofNullable(updatePassword(user, false)).map(p -> {

			// Unlock account if locked
			getUserRepository().unlock(user);

			// Log the action
			logAdminReset(user);
			return p;
		}).orElse(null);
	}

	/**
	 * Log password reset action triggered by authenticated and privileged user.
	 *
	 * @param user Target user to log.
	 */
	private void logAdminReset(final UserOrg user) {
		final var logReset = new PasswordResetAudit();
		logReset.setLogin(user.getId());
		passwordResetRepository.saveAndFlush(logReset);
	}

	/**
	 * Check the current user can reset the given user password.
	 *
	 * @param user The user to alter.
	 * @return The internal representation of found user.
	 */
	private UserOrg checkResetRight(final String user) {
		// Check the user exists
		final var userOrg = getUserRepository().findByIdExpected(securityHelper.getLogin(), Normalizer.normalize(user));

		// Check the company
		final var companyDn = getCompanyRepository().findById(userOrg.getCompany()).getDn();
		if (delegateRepository.findByMatchingDnForWrite(securityHelper.getLogin(), companyDn, DelegateType.TREE).isEmpty()) {
			// Report this attempt to delete a non-writable user
			log.warn("Attempt to reset the password of a user '{}' out of scope", user);
			throw new ValidationJsonException(USER_KEY, READ_ONLY, "0", "user", "1", user);
		}
		return userOrg;
	}

	/**
	 * Check the current user can delete, enable or disable the given user entry.
	 *
	 * @param user The user to alter.
	 * @param mode Declared action, only used there for the log.
	 * @return The internal representation of found user.
	 */
	private UserOrg checkDeletionRight(final String user, final String mode) {
		// Check the user exists
		final var userOrg = getUserRepository().findByIdExpected(securityHelper.getLogin(), Normalizer.normalize(user));

		// Check the company
		final var companyDn = getCompanyRepository().findById(userOrg.getCompany()).getDn();
		if (delegateRepository.findByMatchingDnForWrite(securityHelper.getLogin(), companyDn, DelegateType.COMPANY).isEmpty()) {
			// Report this attempt to delete a non-writable user
			log.warn("Attempt to {} a user '{}' out of scope", mode, user);
			throw new ValidationJsonException(USER_KEY, READ_ONLY, "0", "user", "1", user);
		}
		return userOrg;
	}

	/**
	 * Check the groups of given users would contain at least another user when it will be deleted.
	 *
	 * @param userOrg   User o delete and to check the memberships.
	 * @param allGroups Map of group by groupName
	 */
	private void checkLastMemberInGroups(final UserOrg userOrg, final Map<String, GroupOrg> allGroups) {
		for (final var group : userOrg.getGroups()) {
			if (allGroups.get(group).getMembers().size() == 1) {
				throw new ValidationJsonException(USER_KEY, "last-member-of-group", "user", userOrg.getId(), GROUP, group);
			}
		}
	}

	/**
	 * Generate a new password of given user and tag it as secured. The password generation is delegated to the first
	 * password plug-in available. When no plug-in is found, the user is not tagged as secured.
	 *
	 * @param user  The user to update.
	 * @param quiet Flag to turn off the possible notification such as mail.
	 * @return The new generated password. When <code>null</code> no password could be generated, and the user is not
	 * tagged as secured.
	 */
	protected String updatePassword(final UserOrg user, final boolean quiet) {
		return applicationContext.getBeansOfType(IPasswordGenerator.class).values().stream().findFirst().map(p -> {
			// Have to generate a new password
			final var password = p.generate(user.getId(), quiet);

			// This user is now secured
			user.setSecured(true);
			return password;
		}).orElse(null);
	}

	/**
	 * Return the {@link UserOrg} list corresponding to the given attribute/value without using cache for the search,
	 * but using it for the instances.
	 *
	 * @param attribute The attribute name to match.
	 * @param value     The attribute value to match.
	 * @return the found users. May be empty.
	 */
	public List<UserOrg> findAllBy(final String attribute, final String value) {
		return getUserRepository().findAllBy(attribute, value);
	}

	/**
	 * Return the {@link UserOrg} corresponding to the given attribute/value without using cache.
	 *
	 * @param user The user to find. A normalized form will be used for the search.
	 * @return the found user or <code>null</code> when not found. Groups are not fetched for this operation.
	 */
	public UserOrg findByIdNoCache(final String user) {
		return getUserRepository().findByIdNoCache(Normalizer.normalize(user));
	}

	/**
	 * Update internal user with the new user. Note the security is not checked there.
	 *
	 * @param userOrg The internal user to update. Note this must be the internal instance
	 * @param newUser The new user data. Note this will not be the stored instance.
	 */
	private void updateCompanyAsNeeded(final UserOrg userOrg, final UserOrg newUser) {
		// Check the company
		if (ObjectUtils.notEqual(userOrg.getCompany(), newUser.getCompany())) {
			// Move the user
			getUserRepository().move(userOrg, getCompanyRepository().findById(newUser.getCompany()));
		}
	}

	/**
	 * Return the group corresponding to the given department.
	 *
	 * @param department The department to match.
	 * @return The group corresponding to the given department or <code>null</code>.
	 */
	private GroupOrg toDepartmentGroup(final String department) {
		return Optional.ofNullable(department).map(getGroupRepository()::findByDepartment).orElse(null);
	}

	/**
	 * Update internal user with the new user for following attributes : department and local identifier. Note the
	 * security is not checked there.
	 *
	 * @param userOrg The user to update. Note this must be the internal instance.
	 * @param newUser The new user data. Note this will not be the stored instance.
	 */
	public void mergeUser(final UserOrg userOrg, final UserOrg newUser) {
		var needUpdate = false;

		// Merge department
		if (ObjectUtils.notEqual(userOrg.getDepartment(), newUser.getDepartment())) {
			// Remove membership from the old department if exist
			Optional.ofNullable(toDepartmentGroup(userOrg.getDepartment())).ifPresent(g -> getGroupRepository().removeUser(userOrg, g.getId()));

			// Add membership to the new department if exist
			Optional.ofNullable(toDepartmentGroup(newUser.getDepartment())).ifPresent(g -> getGroupRepository().addUser(userOrg, g.getId()));

			userOrg.setDepartment(newUser.getDepartment());
			needUpdate = true;
		}

		// Merge local identifier
		if (ObjectUtils.notEqual(userOrg.getLocalId(), newUser.getLocalId())) {
			userOrg.setLocalId(newUser.getLocalId());
		}

		// Updated as needed
		if (needUpdate) {
			getUserRepository().updateUser(userOrg);
		}
	}

	/**
	 * Decorate the session with the IAM user details ({@code userSettings.userDetails}) and forward the
	 * {@code service:id:user-display} configuration driving the username displayed by the UI:
	 * <ul>
	 * <li>{@code id} (default): the login</li>
	 * <li>{@code mail}: the first attached mail, fallback to {@code id}</li>
	 * <li>{@code mail-short}: same as {@code mail} with the domain part dropped</li>
	 * <li>any user attribute name ({@code firstName}, {@code lastName}, {@code company}, ...), also resolved
	 * in the {@code customAttributes} map, fallback to {@code id}</li>
	 * <li>an expression combining <code>${token}</code> placeholders and literal text, e.g.
	 * <code>${firstName} ${lastName}</code> — each token is one of the modes above; unresolved tokens render
	 * empty and a blank result falls back to {@code id}</li>
	 * </ul>
	 * The resolution itself happens in the UI from the forwarded raw details.
	 */
	@Override
	public void decorate(final SessionSettings settings) {
		try {
			// Add the user details when available
			settings.getUserSettings().put("userDetails", findById(settings.getUserName()));
		} catch (final ValidationJsonException _) {
			// Ignore this error
			log.debug("User being authenticated is not defined in primary identity provider ");
		} catch (final RuntimeException re) {
			// A broken identity provider (misconfigured primary node, unreachable directory) must not lock everyone
			// out: the session is created without the user details, and the administrators can still fix it
			log.warn("User details of '{}' are unavailable from the primary identity provider: {}",
					settings.getUserName(), re.getMessage());
		}
		// Add user display and the visual identifier configuration (see CONF_VISUAL_ID_NAME / CONF_VISUAL_ID_LABEL).
		// The application settings are shared by every session: always recompute, so that a configuration change
		// applies to the next session without a restart.
		final var data = settings.getApplicationSettings().getData();
		putOrRemove(data, "service:id:user-display", getDisplayConfiguration("service:id:user-display"));
		putOrRemove(data, CONF_VISUAL_ID_NAME, resolveVisualIdName(getDisplayConfiguration(CONF_VISUAL_ID_NAME)));
		putOrRemove(data, CONF_VISUAL_ID_LABEL, getDisplayConfiguration(CONF_VISUAL_ID_LABEL));
		// Add the custom attribute names of the primary identity provider, edited by the user form
		try {
			putOrRemove(data, CONF_CUSTOM_ATTRIBUTES, String.join(",", getUserRepository().getCustomAttributes()));
		} catch (final RuntimeException re) {
			log.debug("Custom attributes are not available from the primary identity provider", re);
		}
		// Add the attributes locked after the creation, shown read-only by the user form
		putOrRemove(data, IdentityResource.PARAMETER_READ_ONLY_ATTRIBUTES, String.join(",", getReadOnlyAttributes()));
	}

	private static void putOrRemove(final Map<String, String> data, final String key, final String value) {
		final var trimmed = StringUtils.trimToNull(value);
		if (trimmed == null) {
			data.remove(key);
		} else {
			data.put(key, trimmed);
		}
	}

	/**
	 * Configuration value forwarded to the UI as-is. Display expressions such as {@code ${firstName} ${lastName}}
	 * are placeholders for the UI, NOT for the Spring Environment: the regular resolution
	 * ({@link ConfigurationResource#get(String)}) tries to expand them and throws — which would break every
	 * session. On such an unresolvable placeholder, the stored value is returned raw (decrypted as needed).
	 *
	 * @param name The configuration name.
	 * @return The value, or {@code null} when undefined.
	 */
	private String getDisplayConfiguration(final String name) {
		try {
			return configuration.get(name);
		} catch (final IllegalArgumentException _) {
			// Unresolvable placeholder: read the stored value without any resolution
			return Optional.ofNullable(configurationRepository.findByName(name)).map(SystemConfiguration::getValue)
					.map(StringUtils::trimToNull).map(cryptoHelper::decryptAsNeeded).orElse(null);
		}
	}

	@Override
	public Collection<GrantedAuthority> getGrantedAuthorities(final String username) {
		// Check if the user lock status without using cache
		final var rawUserOrg = getUserRepository().toUser(Normalizer.normalize(username));
		final var roles = new HashSet<GrantedAuthority>();
		if (rawUserOrg != null) {
			for (var group : CollectionUtils.emptyIfNull(rawUserOrg.getGroups())) {
				roles.add(new SimpleGrantedAuthority(group.toUpperCase()));
				roles.add(new SimpleGrantedAuthority(group.toLowerCase()));
				roles.add(new SimpleGrantedAuthority(group));
			}
			log.debug("Granted roles for user {} ({}): {}. ", username, rawUserOrg.getLocalId(), roles);
		}
		return roles;
	}
}
