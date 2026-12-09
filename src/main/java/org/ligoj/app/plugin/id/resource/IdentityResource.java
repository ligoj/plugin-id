/*
 * Licensed under MIT (https://github.com/ligoj/ligoj/blob/master/LICENSE)
 */
package org.ligoj.app.plugin.id.resource;

import lombok.extern.slf4j.Slf4j;
import org.ligoj.app.dao.ParameterRepository;
import org.ligoj.app.model.Node;
import org.ligoj.app.model.Parameter;
import org.ligoj.app.resource.plugin.AbstractServicePlugin;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;

/**
 * The identity service.
 */
@Component
@Slf4j
public class IdentityResource extends AbstractServicePlugin {

	/**
	 * Plug-in key.
	 */
	public static final String SERVICE_URL = BASE_URL + "/id";

	/**
	 * Plug-in key.
	 */
	public static final String SERVICE_KEY = SERVICE_URL.replace('/', ':').substring(1);

	/**
	 * Normalized Group name (CN).
	 */
	public static final String PARAMETER_GROUP = SERVICE_KEY + ":group";

	/**
	 * Normalized parent Group name (CN).
	 */
	public static final String PARAMETER_PARENT_GROUP = SERVICE_KEY + ":parent-group";

	/**
	 * Normalized Organizational Unit (OU).
	 */
	public static final String PARAMETER_OU = SERVICE_KEY + ":ou";

	/**
	 * Pattern determining the login is valid for an authentication.
	 */
	public static final String PARAMETER_UID_PATTERN = SERVICE_KEY + ":uid-pattern";

	/**
	 * Custom user attribute names, comma or space separated, the identity provider exposes as
	 * {@link org.ligoj.app.iam.SimpleUser#getCustomAttributes()} and lets the user dialog edit. A node parameter of
	 * the identity service: available on every identity tool node, the tool plugins read it to know which attributes
	 * to load. Supersedes the tool-level declarations such as <code>service:id:ldap:people-custom-attributes</code>.
	 */
	public static final String PARAMETER_PEOPLE_CUSTOM_ATTRIBUTES = SERVICE_KEY + ":people-custom-attributes";

	/**
	 * User attribute names, comma or space separated, that cannot be updated after the creation: <code>firstName</code>,
	 * <code>lastName</code>, <code>company</code>, <code>department</code>, <code>localId</code>, <code>mail</code>
	 * (the address list) or <code>customAttributes.&lt;name&gt;</code>. Unknown names are ignored. The API refuses an
	 * update changing one of them and the user dialog shows them read-only. A node parameter of the identity service.
	 */
	public static final String PARAMETER_READ_ONLY_ATTRIBUTES = SERVICE_KEY + ":read-only-attributes";

	@Override
	public String getKey() {
		return SERVICE_KEY;
	}

	@Autowired
	private ParameterRepository parameterRepository;

	@Override
	public List<Class<?>> getInstalledEntities() {
		return Arrays.asList(Node.class, Parameter.class);
	}

	/**
	 * The group of a subscription is read by a database query: its value cannot be a reference to an external secret.
	 * The plugin data being inserted only, an existing parameter is updated here.
	 */
	@Override
	public void update(final String oldVersion) {
		parameterRepository.findById(PARAMETER_GROUP).filter(p -> !Boolean.FALSE.equals(p.getAvailableForExternal()))
				.ifPresent(p -> {
					log.info("Parameter {} now refuses external values", PARAMETER_GROUP);
					p.setAvailableForExternal(false);
				});
	}

}
