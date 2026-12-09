/*
 * Licensed under MIT (https://github.com/ligoj/ligoj/blob/master/LICENSE)
 */
package org.ligoj.app.plugin.id;

import jakarta.transaction.Transactional;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.ligoj.app.AbstractAppTest;
import org.ligoj.app.dao.ParameterRepository;
import org.ligoj.app.model.Node;
import org.ligoj.app.model.Parameter;
import org.ligoj.app.plugin.id.resource.IdentityResource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.Rollback;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Test class of {@link IdentityResource}
 */
@ExtendWith(SpringExtension.class)
@ContextConfiguration(locations = "classpath:/META-INF/spring/application-context-test.xml")
@Rollback
@Transactional
class IdentityResourceTest extends AbstractAppTest {

	@Autowired
	private IdentityResource resource;

	@Autowired
	private ParameterRepository parameterRepository;

	@BeforeEach
	void prepare() throws IOException {
		persistEntities("csv", new Class<?>[]{Node.class, Parameter.class}, StandardCharsets.UTF_8);
	}

	@Test
	void csvRefusesExternalGroup() {
		Assertions.assertEquals(Boolean.FALSE, parameterRepository.findOneExpected(IdentityResource.PARAMETER_GROUP).getAvailableForExternal());
		Assertions.assertNull(parameterRepository.findOneExpected(IdentityResource.PARAMETER_OU).getAvailableForExternal());
	}

	@Test
	void updateRefusesExternalGroup() {
		parameterRepository.findOneExpected(IdentityResource.PARAMETER_GROUP).setAvailableForExternal(null);
		resource.update("x");
		Assertions.assertEquals(Boolean.FALSE, parameterRepository.findOneExpected(IdentityResource.PARAMETER_GROUP).getAvailableForExternal());
		resource.update("x");
		Assertions.assertEquals(Boolean.FALSE, parameterRepository.findOneExpected(IdentityResource.PARAMETER_GROUP).getAvailableForExternal());
	}

	@Test
	void updateNoGroupParameter() {
		parameterRepository.deleteById(IdentityResource.PARAMETER_GROUP);
		resource.update("x");
		Assertions.assertFalse(parameterRepository.existsById(IdentityResource.PARAMETER_GROUP));
	}

	@Test
	void getKey() {
		Assertions.assertEquals("service:id", resource.getKey());
	}

	@Test
	void getInstalledEntities() {
		Assertions.assertTrue(resource.getInstalledEntities().contains(Node.class));
		Assertions.assertTrue(resource.getInstalledEntities().contains(Parameter.class));
	}

}
