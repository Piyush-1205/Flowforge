package com.piyush.flowforge.worker;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/** Workers reach state only through the control plane API (ADR-001); the enforcer plugin checks the same for jars. */
@AnalyzeClasses(packages = "com.piyush.flowforge.worker", importOptions = ImportOption.DoNotIncludeTests.class)
class WorkerArchitectureTest {

	@ArchTest
	static final ArchRule noDatabaseAccess = noClasses().should()
		.dependOnClassesThat()
		.resideInAnyPackage("java.sql..", "javax.sql..", "org.springframework.jdbc..", "org.postgresql..");

	@ArchTest
	static final ArchRule noControlPlaneInternals = noClasses().should()
		.dependOnClassesThat()
		.resideInAnyPackage("com.piyush.flowforge.controller..", "com.piyush.flowforge.service..",
				"com.piyush.flowforge.repository..", "com.piyush.flowforge.domain..", "com.piyush.flowforge.scheduler..");
}
