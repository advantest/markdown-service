/*
 * Copyright © 2026 Advantest Europe GmbH
 * SPDX-License-Identifier: BSD-3-Clause
 */
package com.advantest.markdown.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.StringReader;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;

import com.advantest.flexmark.ext.jira.tickets.JiraTicketExtension;
import com.advantest.flexmark.ext.plantuml.PlantUmlExtension;
import com.advantest.markdown.MarkdownCustomization;
import com.advantest.markdown.service.validation.MarkdownIssueTypes;
import com.advantest.markdown.service.validation.MarkdownValidationRun;
import com.advantest.markdown.service.validation.ValidationIssue;
import com.advantest.markdown.service.validation.uri.HttpUriReachabilityChecker;
import com.advantest.markdown.service.validation.uri.UriReachability;
import com.advantest.markdown.service.validation.uri.UriReachabilityChecker;
import com.advantest.resources.RelativePathResourceResolver;
import com.advantest.resources.Resource;
import com.advantest.resources.ResourceKind;
import com.advantest.resources.UnresolvedResource;
import com.vladsch.flexmark.html.AttributeProvider;
import com.vladsch.flexmark.html.AttributeProviderFactory;
import com.vladsch.flexmark.html.HtmlRenderer;
import com.vladsch.flexmark.html.IndependentAttributeProviderFactory;
import com.vladsch.flexmark.html.renderer.AttributablePart;
import com.vladsch.flexmark.html.renderer.LinkResolverContext;
import com.vladsch.flexmark.util.ast.Document;
import com.vladsch.flexmark.util.ast.Node;
import com.vladsch.flexmark.util.data.DataKey;
import com.vladsch.flexmark.util.data.MutableDataHolder;
import com.vladsch.flexmark.util.data.NullableDataKey;
import com.vladsch.flexmark.util.html.MutableAttributes;

/**
 * Tests that {@link MarkdownService.Builder} forwards all customizations to the underlying
 * Markdown parser and HTML renderer.
 */
class MarkdownServiceBuilderTest {

	private static final String JIRA_TICKET_MARKDOWN = "See ticket ABC-123.";

	private static final NullableDataKey<String> NULLABLE_TEST_KEY =
			new NullableDataKey<>("NULLABLE_TEST_KEY", "some default");

	/** Marks every rendered HTML element with an attribute, so we can detect that it was applied. */
	private static final class MarkerExtension implements HtmlRenderer.HtmlRendererExtension {

		@Override
		public void rendererOptions(@NotNull MutableDataHolder options) {
			// no changes
		}

		@Override
		public void extend(@NotNull HtmlRenderer.Builder htmlRendererBuilder, @NotNull String rendererType) {
			htmlRendererBuilder.attributeProviderFactory(factory());
		}

		private static AttributeProviderFactory factory() {
			return new IndependentAttributeProviderFactory() {
				@Override
				public AttributeProvider apply(LinkResolverContext context) {
					return new AttributeProvider() {
						@Override
						public void setAttributes(Node node, AttributablePart part, MutableAttributes attributes) {
							if (part == AttributablePart.NODE) {
								attributes.addValue("data-marker", "set");
							}
						}
					};
				}
			};
		}
	}

	/** A resource saying the same text wherever it was resolved from. */
	private static final class FixedTextResource implements Resource {

		private static final String TEXT = "@startuml\nclass Foo\n@enduml\n";

		private final String path;

		private FixedTextResource(String path) {
			this.path = path;
		}

		@Override
		public String getResolvedPath() {
			return this.path;
		}

		@Override
		public boolean exists() {
			return true;
		}

		@Override
		public Optional<ResourceKind> getKind() {
			return Optional.of(ResourceKind.FILE);
		}

		@Override
		public BufferedReader readContents() {
			return new BufferedReader(new StringReader(TEXT));
		}
	}

	@Test
	void builderCreatesUsableService() {
		MarkdownService service = MarkdownService.builderNotCheckingUriReachability().build();

		assertNotNull(service);
		assertTrue(Pattern.compile("<em[^>]*>world</em>")
				.matcher(service.parseMarkdownAndRenderHtml("Hello *world*")).find());
	}

	@Test
	void withExtensionAffectsRenderedOutput() {
		MarkdownService service = MarkdownService.builderNotCheckingUriReachability()
				.withExtension(new MarkerExtension())
				.build();

		assertTrue(service.parseMarkdownAndRenderHtml("# Title").contains("data-marker=\"set\""));
	}

	@Test
	void withExtensionKeepsDefaultExtensions() {
		MarkdownService service = MarkdownService.builderNotCheckingUriReachability()
				.withExtension(new MarkerExtension())
				.build();

		// tables are enabled by one of the default extensions
		String html = service.parseMarkdownAndRenderHtml("| a | b |\n|---|---|\n| 1 | 2 |\n");

		assertTrue(html.contains("<table"), html);
	}

	@Test
	void withOptionAffectsRenderedOutput() {
		String customJiraUrl = "https://example.com/browse/";

		MarkdownService service = MarkdownService.builderNotCheckingUriReachability()
				.withOption(JiraTicketExtension.JIRA_URL, customJiraUrl)
				.build();

		assertTrue(service.parseMarkdownAndRenderHtml(JIRA_TICKET_MARKDOWN).contains(customJiraUrl), customJiraUrl);
	}

	@Test
	void withOptionAcceptsNullValuesForNullableDataKeys() {
		MarkdownService service = MarkdownService.builderNotCheckingUriReachability()
				.withOption(NULLABLE_TEST_KEY, null)
				.build();

		assertNotNull(service);
	}

	@Test
	void withCustomizationIsApplied() {
		String customJiraUrl = "https://example.com/from-customization/";

		MarkdownService service = MarkdownService.builderNotCheckingUriReachability()
				.withCustomization(options -> options.set(JiraTicketExtension.JIRA_URL, customJiraUrl))
				.build();

		assertTrue(service.parseMarkdownAndRenderHtml(JIRA_TICKET_MARKDOWN).contains(customJiraUrl), customJiraUrl);
	}

	@Test
	void customizationsAreAppliedInRegistrationOrder() {
		List<String> applicationOrder = new ArrayList<>();

		MarkdownService service = MarkdownService.builderNotCheckingUriReachability()
				.withCustomization(options -> {
					applicationOrder.add("first");
					options.set(JiraTicketExtension.JIRA_URL, "https://example.com/first/");
				})
				.withCustomization(options -> {
					applicationOrder.add("second");
					options.set(JiraTicketExtension.JIRA_URL, "https://example.com/second/");
				})
				.build();

		assertEquals(List.of("first", "second"), applicationOrder);
		// the last customization wins
		assertTrue(service.parseMarkdownAndRenderHtml(JIRA_TICKET_MARKDOWN)
				.contains("https://example.com/second/"));
	}

	@Test
	void builderRejectsNullArguments() {
		MarkdownService.Builder builder = MarkdownService.builderNotCheckingUriReachability();

		assertThrows(IllegalArgumentException.class, () -> builder.withExtension(null));
		assertThrows(IllegalArgumentException.class, () -> builder.withOption((DataKey<String>) null, "value"));
		assertThrows(IllegalArgumentException.class, () -> builder.withOption(JiraTicketExtension.JIRA_URL, null));
		assertThrows(IllegalArgumentException.class,
				() -> builder.withOption((NullableDataKey<String>) null, "value"));
		assertThrows(IllegalArgumentException.class, () -> builder.withCustomization((MarkdownCustomization) null));
		assertThrows(IllegalArgumentException.class, () -> builder.withUriResolver(null));
		assertThrows(IllegalArgumentException.class,
				() -> builder.withRelativePathResourceResolver(null));
	}

	@Test
	void builderTakesTheResolverOfAPathOfItsOwn() {
		RelativePathResourceResolver ownResolver =
				(linkTarget, document) -> new UnresolvedResource(linkTarget);

		MarkdownService service = MarkdownService.builderNotCheckingUriReachability()
				.withRelativePathResourceResolver(ownResolver)
				.build();

		assertNotNull(service);
		// the resolver is asked by the rules about the resource a link points to, which a target
		// this short never reaches, so all we can check here is that a service with it validates
		// as before
		assertTrue(service.validateMarkdown("[label]()").size() == 1);
	}

	@Test
	void builderReportsAPathNamingItsResourceOnItsOwnWhereverTheDocumentsComeFrom() {
		RelativePathResourceResolver ownResolver =
				(linkTarget, document) -> new UnresolvedResource(linkTarget);

		MarkdownService service = MarkdownService.builderNotCheckingUriReachability()
				.withRelativePathResourceResolver(ownResolver)
				.build();

		// such a path leads to the resource on one machine only, wherever the documents come from
		List<ValidationIssue> issues = service.validateMarkdown("[label](/absolute/path/guide.md)");

		assertEquals(1, issues.size());
		assertEquals(MarkdownIssueTypes.LINK_FILES_ABSOLUTE_TARGET_PATH, issues.get(0).issueTypeId());
	}

	@Test
	void builderResolvesInTheLocalFileSystemWhenAskedTo() {
		MarkdownService service = MarkdownService.builderNotCheckingUriReachability()
				.withLocalFileSystemResourceResolver()
				.build();

		assertNotNull(service);
		assertTrue(service.validateMarkdown("[label]()").size() == 1);
	}

	@Test
	void theResolverOfTheBuilderAlsoAnswersWhatADocumentRefersTo() {
		MarkdownService service = MarkdownService.builderNotCheckingUriReachability()
				.withRelativePathResourceResolver((linkTarget, document) -> new FixedTextResource(linkTarget))
				.build();

		Document document = service.parseMarkdown("![diagram](diagrams/classes.puml)",
				new UnresolvedResource("readme.md"));

		assertEquals(FixedTextResource.TEXT,
				PlantUmlExtension.KEY_DOCUMENT_PATH_TO_FILE_CONTENTS_MAP.get(document)
						.get("diagrams/classes.puml"));
	}

	@Test
	void noAddressIsAskedAboutUnlessTheBuilderIsTold() {
		MarkdownService service = MarkdownService.builderNotCheckingUriReachability().build();

		assertTrue(service.getUriReachabilityChecker().isEmpty());
	}

	@Test
	void builderAsksAddressesWithTheShippedCheckWhenAskedTo() {
		MarkdownService service = MarkdownService.builderNotCheckingUriReachability()
				.withUriReachabilityCheck()
				.build();

		assertInstanceOf(HttpUriReachabilityChecker.class,
				service.getUriReachabilityChecker().orElseThrow());
	}

	@Test
	void builderCheckingUriReachabilityBringsTheShippedCheckAlong() {
		MarkdownService service = MarkdownService.builderCheckingUriReachability().build();

		assertInstanceOf(HttpUriReachabilityChecker.class,
				service.getUriReachabilityChecker().orElseThrow());
	}

	@Test
	void builderAsksAddressesWithTheShippedCheckGivenTheTimesItIsTold() {
		MarkdownService service = MarkdownService.builderNotCheckingUriReachability()
				.withUriReachabilityCheck(Duration.ofSeconds(3), Duration.ofSeconds(30))
				.build();

		assertInstanceOf(HttpUriReachabilityChecker.class,
				service.getUriReachabilityChecker().orElseThrow());
	}

	@Test
	void shippedCheckSendsNoMoreRequestsToOneServerAtOnceThanItDefaultsTo() {
		MarkdownService service = MarkdownService.builderCheckingUriReachability().build();

		assertEquals(HttpUriReachabilityChecker.DEFAULT_MAX_NUMBER_OF_PARALLEL_NETWORK_REQUESTS_PER_SERVER,
				assertInstanceOf(HttpUriReachabilityChecker.class, service.getUriReachabilityChecker().orElseThrow())
						.getMaxNumberOfParallelNetworkRequestsPerServer());
	}

	@Test
	void shippedCheckSendsNoMoreRequestsToOneServerAtOnceThanTheBuilderIsTold() {
		MarkdownService toldBefore = MarkdownService.builderNotCheckingUriReachability()
				.withMaxNumberOfParallelNetworkRequestsPerServer(5)
				.withUriReachabilityCheck(Duration.ofSeconds(3), Duration.ofSeconds(30))
				.build();
		MarkdownService toldAfter = MarkdownService.builderNotCheckingUriReachability()
				.withUriReachabilityCheck()
				.withMaxNumberOfParallelNetworkRequestsPerServer(7)
				.build();

		assertEquals(5, assertInstanceOf(HttpUriReachabilityChecker.class,
				toldBefore.getUriReachabilityChecker().orElseThrow()).getMaxNumberOfParallelNetworkRequestsPerServer());
		assertEquals(7, assertInstanceOf(HttpUriReachabilityChecker.class,
				toldAfter.getUriReachabilityChecker().orElseThrow()).getMaxNumberOfParallelNetworkRequestsPerServer());
	}

	@Test
	void builderRefusesALimitAllowingNoRequestAtAll() {
		MarkdownService.Builder builder = MarkdownService.builderNotCheckingUriReachability();

		assertThrows(IllegalArgumentException.class, () -> builder.withMaxNumberOfParallelNetworkRequestsPerServer(0));
		assertThrows(IllegalArgumentException.class, () -> builder.withMaxNumberOfParallelNetworkRequestsPerServer(-1));
	}

	@Test
	void shippedCheckSendsNoMoreRequestsToAllServersAtOnceThanItDefaultsTo() {
		MarkdownService service = MarkdownService.builderCheckingUriReachability().build();

		assertEquals(HttpUriReachabilityChecker.DEFAULT_MAX_NUMBER_OF_PARALLEL_NETWORK_REQUESTS,
				assertInstanceOf(HttpUriReachabilityChecker.class, service.getUriReachabilityChecker().orElseThrow())
						.getMaxNumberOfParallelNetworkRequests());
	}

	@Test
	void shippedCheckSendsNoMoreRequestsToAllServersAtOnceThanTheBuilderIsTold() {
		MarkdownService toldBefore = MarkdownService.builderNotCheckingUriReachability()
				.withMaxNumberOfParallelNetworkRequests(50)
				.withUriReachabilityCheck(Duration.ofSeconds(3), Duration.ofSeconds(30))
				.build();
		MarkdownService toldAfter = MarkdownService.builderNotCheckingUriReachability()
				.withUriReachabilityCheck()
				.withMaxNumberOfParallelNetworkRequests(70)
				.withMaxNumberOfParallelNetworkRequestsPerServer(7)
				.build();

		assertEquals(50, assertInstanceOf(HttpUriReachabilityChecker.class,
				toldBefore.getUriReachabilityChecker().orElseThrow()).getMaxNumberOfParallelNetworkRequests());
		HttpUriReachabilityChecker checkerToldAfter = assertInstanceOf(HttpUriReachabilityChecker.class,
				toldAfter.getUriReachabilityChecker().orElseThrow());
		assertEquals(70, checkerToldAfter.getMaxNumberOfParallelNetworkRequests());
		assertEquals(7, checkerToldAfter.getMaxNumberOfParallelNetworkRequestsPerServer());
	}

	@Test
	void builderRefusesALimitOverAllServersAllowingNoRequestAtAll() {
		MarkdownService.Builder builder = MarkdownService.builderNotCheckingUriReachability();

		assertThrows(IllegalArgumentException.class, () -> builder.withMaxNumberOfParallelNetworkRequests(0));
		assertThrows(IllegalArgumentException.class, () -> builder.withMaxNumberOfParallelNetworkRequests(-1));
	}

	@Test
	void builderTakesNoCheckWhereOnlyTheLimitIsTold() {
		MarkdownService service = MarkdownService.builderNotCheckingUriReachability()
				.withMaxNumberOfParallelNetworkRequests(50)
				.withMaxNumberOfParallelNetworkRequestsPerServer(5)
				.build();

		assertTrue(service.getUriReachabilityChecker().isEmpty());
	}

	@Test
	void builderHandsTheNumberOfFilesValidatedAtOnceToEveryRun() {
		try (MarkdownService service = MarkdownService.builderNotCheckingUriReachability()
				.withMaxNumberOfDocumentsValidatedInParallel(3)
				.build();
				MarkdownValidationRun run = service.createValidationRun()) {
			assertEquals(3, run.getMaxNumberOfDocumentsValidatedInParallel());
		}
	}

	@Test
	void builderLetsARunValidateTheDefaultNumberOfFilesAtOnceIfNothingIsTold() {
		try (MarkdownService service = MarkdownService.builderNotCheckingUriReachability().build();
				MarkdownValidationRun run = service.createValidationRun()) {
			assertEquals(MarkdownValidationRun.DEFAULT_MAX_NUMBER_OF_DOCUMENTS_VALIDATED_IN_PARALLEL,
					run.getMaxNumberOfDocumentsValidatedInParallel());
		}
	}

	@Test
	void builderRefusesToValidateNoFileAtOnce() {
		MarkdownService.Builder builder = MarkdownService.builderNotCheckingUriReachability();

		assertThrows(IllegalArgumentException.class, () -> builder.withMaxNumberOfDocumentsValidatedInParallel(0));
		assertThrows(IllegalArgumentException.class, () -> builder.withMaxNumberOfDocumentsValidatedInParallel(-1));
	}

	@Test
	void shippedCheckReplacesACheckOfItsOwnToldEarlier() {
		UriReachabilityChecker ownChecker =
				executor -> targetUri -> CompletableFuture.completedFuture(new UriReachability.Answered(200));

		MarkdownService service = MarkdownService.builderNotCheckingUriReachability()
				.withUriReachabilityCheck(ownChecker)
				.withUriReachabilityCheck()
				.build();

		assertInstanceOf(HttpUriReachabilityChecker.class, service.getUriReachabilityChecker().orElseThrow());
	}

	@Test
	void builderRefusesTimesThatMakeNoSense() {
		MarkdownService.Builder builder = MarkdownService.builderNotCheckingUriReachability();

		assertThrows(IllegalArgumentException.class,
				() -> builder.withUriReachabilityCheck(null, Duration.ofSeconds(5)));
		assertThrows(IllegalArgumentException.class,
				() -> builder.withUriReachabilityCheck(Duration.ZERO, Duration.ofSeconds(5)));
		assertThrows(IllegalArgumentException.class,
				() -> builder.withUriReachabilityCheck(Duration.ofSeconds(15), Duration.ofSeconds(2)));
	}

	@Test
	void builderTakesACheckOfItsOwn() {
		UriReachabilityChecker ownChecker =
				executor -> targetUri -> CompletableFuture.completedFuture(new UriReachability.Answered(200));

		MarkdownService service = MarkdownService.builderNotCheckingUriReachability()
				.withUriReachabilityCheck(ownChecker)
				.build();

		assertSame(ownChecker, service.getUriReachabilityChecker().orElseThrow());
	}

	@Test
	void laterCheckReplacesTheEarlierOne() {
		UriReachabilityChecker ownChecker =
				executor -> targetUri -> CompletableFuture.completedFuture(new UriReachability.Answered(200));

		MarkdownService service = MarkdownService.builderNotCheckingUriReachability()
				.withUriReachabilityCheck()
				.withUriReachabilityCheck(ownChecker)
				.build();

		assertSame(ownChecker, service.getUriReachabilityChecker().orElseThrow());
	}

	@Test
	void builderRefusesACheckThatIsNotThere() {
		MarkdownService.Builder builder = MarkdownService.builderNotCheckingUriReachability();

		assertThrows(IllegalArgumentException.class, () -> builder.withUriReachabilityCheck(null));
	}

	@Test
	void darkModeRendersPlantUmlDiagramsWithDarkBackground() {
		String markdown = "```plantuml\n@startuml\nAlice -> Bob : Hello\n@enduml\n```\n";
		try (MarkdownService service = new MarkdownService()) {
			String dark = service.parseMarkdownAndRenderHtml(markdown, UnresolvedResource.UNKNOWN_DOCUMENT, true);
			String light = service.parseMarkdownAndRenderHtml(markdown, UnresolvedResource.UNKNOWN_DOCUMENT, false);

			assertTrue(dark.contains("background: #1B1B1B;"), dark);
			assertFalse(dark.contains("background: #FFFFFF;"), dark);
			assertTrue(light.contains("background: #FFFFFF;"), light);
		}
	}
}
