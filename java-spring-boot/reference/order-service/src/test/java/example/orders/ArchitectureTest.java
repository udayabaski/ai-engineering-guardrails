package example.orders;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods;
import static com.tngtech.archunit.library.Architectures.layeredArchitecture;
import static com.tngtech.archunit.library.GeneralCodingRules.NO_CLASSES_SHOULD_ACCESS_STANDARD_STREAMS;
import static com.tngtech.archunit.library.GeneralCodingRules.NO_CLASSES_SHOULD_THROW_GENERIC_EXCEPTIONS;
import static com.tngtech.archunit.library.GeneralCodingRules.NO_CLASSES_SHOULD_USE_FIELD_INJECTION;
import static com.tngtech.archunit.library.GeneralCodingRules.NO_CLASSES_SHOULD_USE_JAVA_UTIL_LOGGING;

import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import jakarta.persistence.Entity;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.RestController;

/** Architecture and Spring proxy rules, checked on the compiled classes. */
@AnalyzeClasses(packages = "example.orders", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {
  @ArchTest
  static final ArchRule LAYERS_ARE_RESPECTED =
      layeredArchitecture()
          .consideringOnlyDependenciesInLayers()
          .layer("Api")
          .definedBy("..api..")
          .layer("Messaging")
          .definedBy("..messaging..")
          .layer("Service")
          .definedBy("..service..")
          .layer("Persistence")
          .definedBy("..persistence..")
          .whereLayer("Api")
          .mayNotBeAccessedByAnyLayer()
          .whereLayer("Messaging")
          .mayNotBeAccessedByAnyLayer()
          .whereLayer("Service")
          .mayOnlyBeAccessedByLayers("Api", "Messaging")
          .whereLayer("Persistence")
          .mayOnlyBeAccessedByLayers("Service", "Messaging");

  /** Entities never reach the HTTP API: no lazy-loading surprises, no leaked internal fields. */
  @ArchTest
  static final ArchRule API_DOES_NOT_EXPOSE_ENTITIES =
      noClasses()
          .that()
          .resideInAPackage("..api..")
          .should()
          .dependOnClassesThat()
          .areAnnotatedWith(Entity.class);

  @ArchTest
  static final ArchRule CONTROLLERS_LIVE_IN_API =
      classes().that().areAnnotatedWith(RestController.class).should().resideInAPackage("..api..");

  @ArchTest
  static final ArchRule SERVICES_LIVE_IN_SERVICE =
      classes().that().areAnnotatedWith(Service.class).should().resideInAPackage("..service..");

  @ArchTest
  static final ArchRule NO_TRANSACTIONS_IN_THE_WEB_LAYER =
      noMethods()
          .that()
          .areDeclaredInClassesThat()
          .resideInAPackage("..api..")
          .should()
          .beAnnotatedWith(Transactional.class);

  /**
   * Spring applies @Transactional, @Async and caching through a proxy. A call from the same class
   * bypasses the proxy, so the annotation silently does nothing.
   */
  @ArchTest
  static final ArchRule PROXY_METHODS_ARE_NOT_SELF_INVOKED =
      methods()
          .that()
          .areAnnotatedWith(Transactional.class)
          .or()
          .areAnnotatedWith(Async.class)
          .or()
          .areAnnotatedWith(Cacheable.class)
          .or()
          .areAnnotatedWith(CacheEvict.class)
          .should(notBeCalledFromTheirOwnClass());

  @ArchTest
  static final ArchRule CONSTRUCTOR_INJECTION_ONLY = NO_CLASSES_SHOULD_USE_FIELD_INJECTION;

  @ArchTest
  static final ArchRule NO_GENERIC_EXCEPTIONS = NO_CLASSES_SHOULD_THROW_GENERIC_EXCEPTIONS;

  @ArchTest static final ArchRule NO_STANDARD_STREAMS = NO_CLASSES_SHOULD_ACCESS_STANDARD_STREAMS;

  @ArchTest static final ArchRule NO_JAVA_UTIL_LOGGING = NO_CLASSES_SHOULD_USE_JAVA_UTIL_LOGGING;

  private static ArchCondition<JavaMethod> notBeCalledFromTheirOwnClass() {
    return new ArchCondition<>("not be called from their own class (the call bypasses the proxy)") {
      @Override
      public void check(JavaMethod method, ConditionEvents events) {
        method.getCallsOfSelf().stream()
            .filter(call -> call.getOriginOwner().equals(method.getOwner()))
            .forEach(call ->
                events.add(
                    SimpleConditionEvent.violated(
                        method, call.getDescription() + " bypasses the Spring proxy")));
      }
    };
  }
}
