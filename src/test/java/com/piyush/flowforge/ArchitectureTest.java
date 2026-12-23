package com.piyush.flowforge;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

@AnalyzeClasses(packages = "com.piyush.flowforge", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

	@ArchTest
	static final ArchRule domainIsPureJava = classes().that()
		.resideInAPackage("..domain..")
		.should()
		.onlyDependOnClassesThat()
		.resideInAnyPackage("java..", "..domain..");

	@ArchTest
	static final ArchRule taskSpiIsPureJava = classes().that()
		.resideInAPackage("..taskspi..")
		.should()
		.onlyDependOnClassesThat()
		.resideInAnyPackage("java..", "..taskspi..");

	@ArchTest
	static final ArchRule controllersDoNotUseRepositories = noClasses().that()
		.resideInAPackage("..controller..")
		.should()
		.dependOnClassesThat()
		.resideInAPackage("..repository..");
}
