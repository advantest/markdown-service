/*
 * Copyright © 2026 Advantest Europe GmbH
 * SPDX-License-Identifier: BSD-3-Clause
 */
package com.advantest.markdown.service;

import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import com.advantest.markdown.MarkdownCustomization;
import com.advantest.markdown.MarkdownParserAndHtmlRenderer;
import com.advantest.markdown.service.resources.ResourceResolverRegistry;
import com.advantest.markdown.service.resources.UnsavedResourceContents;
import com.advantest.markdown.service.resources.walk.DefaultMarkdownValidationResourcesFilter;
import com.advantest.markdown.service.resources.walk.ResourceFilter;
import com.advantest.markdown.service.validation.uri.DefaultHttpUriReachabilityValidator;
import com.advantest.markdown.service.validation.uri.HttpUriReachabilityChecker;
import com.advantest.markdown.service.validation.uri.HttpUriSyntaxValidator;
import com.advantest.markdown.service.validation.uri.UnknownSchemeUriValidator;
import com.advantest.markdown.service.validation.uri.UriReachabilityChecker;
import com.advantest.markdown.service.validation.uri.UriTarget;
import com.advantest.markdown.service.validation.anchor.AnchorTarget;
import com.advantest.markdown.service.validation.anchor.AnchorValidator;
import com.advantest.markdown.service.validation.anchor.MarkdownSectionAnchorValidator;
import com.advantest.markdown.service.validation.uri.UriValidator;
import com.advantest.resources.FileSchemeUriResolver;
import com.advantest.resources.LocalFileSystemResourceResolver;
import com.advantest.resources.RelativePathResourceResolver;
import com.advantest.resources.Resource;
import com.advantest.resources.ResourceResolver;
import com.advantest.resources.UnresolvedResource;
import com.advantest.resources.UriResolver;
import com.advantest.markdown.service.validation.MarkdownValidationRules;
import com.advantest.markdown.service.validation.MarkdownValidationRun;
import com.advantest.markdown.service.validation.ValidationIssue;
import com.advantest.plantuml.PlantUmlSettings;
import com.vladsch.flexmark.util.ast.Document;
import com.vladsch.flexmark.util.ast.Node;
import com.vladsch.flexmark.util.data.DataKey;
import com.vladsch.flexmark.util.data.NullableDataKey;
import com.vladsch.flexmark.util.misc.Extension;

import net.sourceforge.plantuml.security.SecurityProfile;

/**
 * Facade offering Markdown parsing, HTML rendering and validation features.
 * 
 * <p>Use the parameter-less constructor to get a service with the default configuration.
 * If the underlying Markdown parser and HTML renderer needs to be customized, e.g. by adding
 * further flexmark extensions or by setting flexmark options, use a builder:</p>
 * 
 * <pre>
 * MarkdownService service = MarkdownService.builderNotCheckingUriReachability()
 *         .withExtension(SomeFlexmarkExtension.create())
 *         .withOption(SomeExtension.SOME_OPTION, "some value")
 *         .build();
 * </pre>
 * 
 * <p>Neither that builder nor the parameter-less constructor asks an address a document names
 * whether it is there, so nothing here needs a network. Whoever wants the addresses asked about
 * says so, which is what {@link #builderCheckingUriReachability()} is for.</p>
 * 
 * <p>Markdown documents refer to other documents, to images and to directories. Where those live
 * is nothing this service knows: a {@link ResourceResolver} of the surrounding environment answers
 * it, and the same resolver also created the {@link Resource} a document itself came from. Every
 * method taking Markdown source code therefore has a variant taking that resource as well; the
 * variants without it read a document of unknown origin, whose references cannot be resolved.</p>
 * 
 * <p>A service owns what it is made of. Every part handed to its {@link Builder} that is
 * {@link AutoCloseable} &ndash; a resolver, the check asking an address whether it is there, a
 * validator &ndash; is closed when the service is {@link #close() closed}, and so is every part the
 * service created itself. Something the parts use without owning it, e.g. a client several
 * validators share, is handed over with {@link Builder#withPartToClose(AutoCloseable)} and closed
 * after them. A service is meant to live as long as the program using it, e.g. from the start of a
 * plug-in to its end, and to be closed then.</p>
 * 
 * @see ResourceResolver
 */
public class MarkdownService implements AutoCloseable {

	private final MarkdownParserAndHtmlRenderer parserAndRenderer;

	private final MarkdownValidationRules validation;

	private final UriReachabilityChecker uriReachabilityChecker;

	private final UnsavedResourceContents unsavedContents;

	private final ResourceResolverRegistry resourceResolvers;

	private final List<UriValidator> uriValidators;

	private final List<AnchorValidator> anchorValidators;

	private final ResourceFilter resourceFilter;

	private final int maxNumberOfDocumentsValidatedInParallel;

	/** What the parts of this service use without owning it, closed after them. */
	private final List<AutoCloseable> partsToClose;

	/** Everything this service is made of that remembers answers, in no particular order. */
	private final List<CachesHolder> cachesHolders;

	/** The runs this service handed out that may not have been closed yet. */
	private final Set<MarkdownValidationRun> openRuns = ConcurrentHashMap.newKeySet();

	private final AtomicBoolean closed = new AtomicBoolean();

	/**
	 * Creates a service using the default Markdown parser and HTML renderer configuration
	 * and resolving references in the local file system, without asking an address a document
	 * names whether it is there.
	 * Use {@link #builderNotCheckingUriReachability()} if you need to customize the parser, the
	 * renderer or the resolver, and {@link #builderCheckingUriReachability()} if the addresses
	 * shall be asked about.
	 */
	public MarkdownService() {
		this(new UnsavedResourceContents());
	}

	private MarkdownService(UnsavedResourceContents unsavedContents) {
		this(MarkdownParserAndHtmlRenderer.builder()
				.withResourceContentsReader(unsavedContents.readerOfCurrentContents())
				.build(),
				ResourceResolverRegistry.ofLocalFileSystem(), unsavedContents, null, List.of(), List.of(),
				List.of(), defaultResourceFilter(),
				MarkdownValidationRun.DEFAULT_MAX_NUMBER_OF_DOCUMENTS_VALIDATED_IN_PARALLEL);
	}

	private static ResourceFilter defaultResourceFilter() {
		return DefaultMarkdownValidationResourcesFilter.builderWithDefaults().build();
	}

	/**
	 * Creates a service delegating to the given Markdown parser and HTML renderer and resolving
	 * references with the given resolvers, without asking any address whether it is there.
	 * 
	 * <p>The given parser reads what a document refers to as it was given a reader to; the unsaved
	 * contents put into this service reach the validation, not that parser.</p>
	 * 
	 * @param parserAndRenderer the parser and renderer to delegate to, must not be <code>null</code>
	 * @param resourceResolvers the resolvers of everything a document refers to, must not be
	 *                          <code>null</code>
	 */
	MarkdownService(MarkdownParserAndHtmlRenderer parserAndRenderer,
			ResourceResolverRegistry resourceResolvers) {
		this(parserAndRenderer, resourceResolvers, new UnsavedResourceContents(), null, List.of(), List.of(),
				List.of(), defaultResourceFilter(),
				MarkdownValidationRun.DEFAULT_MAX_NUMBER_OF_DOCUMENTS_VALIDATED_IN_PARALLEL);
	}

	/**
	 * Creates a service delegating to the given Markdown parser and HTML renderer, resolving
	 * references with the given resolvers, asking the given check whether an address is there,
	 * handing a target naming a scheme to the given URI validators and a fragment of a target to
	 * the given anchor validators.
	 * 
	 * @param parserAndRenderer the parser and renderer to delegate to, must not be <code>null</code>
	 * @param resourceResolvers the resolvers of everything a document refers to, must not be
	 *                          <code>null</code>
	 * @param unsavedContents the contents a validation run reads instead of what the resources
	 *                        contain, must not be <code>null</code>; the parser is expected to
	 *                        read through them as well
	 * @param uriReachabilityChecker the check asking an address whether it is there, may be
	 *                               <code>null</code>, in which case no address is asked about
	 * @param uriValidators the validators of a target naming a scheme, asked in the given order, so
	 *                      that the first one saying it is responsible answers for a target; the
	 *                      builder hands them over in the reverse of the order they were registered
	 *                      in, must not be <code>null</code>
	 * @param anchorValidators the validators of what a link names inside its target, asked in the
	 *                         given order, so that the first one saying it is responsible answers
	 *                         for a target; the builder hands them over in the reverse of the order
	 *                         they were registered in, must not be <code>null</code>
	 * @param partsToClose what the other parts use without owning it, closed after them in the
	 *                     given order, must not be <code>null</code>
	 * @param resourceFilter the filter deciding which folders a walk of a validation run enters
	 *                       and which files it validates, must not be <code>null</code>
	 * @param maxNumberOfDocumentsValidatedInParallel how many files a walk of a validation run
	 *                                                validates at once, at least one
	 */
	MarkdownService(MarkdownParserAndHtmlRenderer parserAndRenderer,
			ResourceResolverRegistry resourceResolvers,
			UnsavedResourceContents unsavedContents,
			UriReachabilityChecker uriReachabilityChecker,
			List<UriValidator> uriValidators,
			List<AnchorValidator> anchorValidators,
			List<AutoCloseable> partsToClose,
			ResourceFilter resourceFilter,
			int maxNumberOfDocumentsValidatedInParallel) {
		if (parserAndRenderer == null || resourceResolvers == null || unsavedContents == null
				|| uriValidators == null || anchorValidators == null || partsToClose == null
				|| resourceFilter == null) {
			throw new IllegalArgumentException("Arguments must not be null.");
		}
		if (maxNumberOfDocumentsValidatedInParallel < 1) {
			throw new IllegalArgumentException("At least one file has to be validated at once, but "
					+ maxNumberOfDocumentsValidatedInParallel + " were.");
		}
		useTheUsualDotExecutableWhereNobodyNamedOne();
		this.parserAndRenderer = parserAndRenderer;
		this.validation = new MarkdownValidationRules(parserAndRenderer, resourceResolvers,
				withShippedValidators(uriValidators, uriReachabilityChecker),
				withShippedAnchorValidators(anchorValidators, parserAndRenderer));
		this.uriReachabilityChecker = uriReachabilityChecker;
		this.unsavedContents = unsavedContents;
		this.resourceResolvers = resourceResolvers;
		this.uriValidators = List.copyOf(uriValidators);
		this.anchorValidators = List.copyOf(anchorValidators);
		this.partsToClose = List.copyOf(partsToClose);
		this.resourceFilter = resourceFilter;
		this.maxNumberOfDocumentsValidatedInParallel = maxNumberOfDocumentsValidatedInParallel;
		this.cachesHolders = cachesHoldersAmong(uriReachabilityChecker, uriValidators,
				anchorValidators);
	}

	/**
	 * Picks out everything this service was built with that remembers answers, so that
	 * {@link #clearCaches()} reaches it without asking anybody again what the service is made of.
	 */
	private static List<CachesHolder> cachesHoldersAmong(UriReachabilityChecker uriReachabilityChecker,
			List<UriValidator> uriValidators, List<AnchorValidator> anchorValidators) {

		List<CachesHolder> holders = new ArrayList<>();
		Stream.concat(Stream.of(uriReachabilityChecker),
						Stream.concat(uriValidators.stream(), anchorValidators.stream()))
				.filter(CachesHolder.class::isInstance)
				.map(CachesHolder.class::cast)
				.forEach(holders::add);

		return List.copyOf(holders);
	}

	/**
	 * Tells everything this service is made of that remembers answers to forget them, so that the
	 * next document naming an address costs the question again.
	 * 
	 * <p>The check asking an address whether it is there is told, and so is every
	 * {@link Builder#withUriValidator(UriValidator) registered validator} and every
	 * {@link Builder#withAnchorValidator(AnchorValidator) registered anchor validator} saying with
	 * {@link CachesHolder} that it remembers something. A part that remembers nothing is not
	 * touched, and a service nothing of which remembers anything does nothing here.</p>
	 * 
	 * <p>Say this where the answers may have gone stale, e.g. in a program running for a day, or
	 * where a document that was reported unreachable is known to be there by now. It may be said
	 * while documents are being validated; what is already being waited for is not taken back.</p>
	 * 
	 * @throws IllegalStateException if the service was closed
	 */
	public void clearCaches() {
		requireOpen();
		this.cachesHolders.forEach(CachesHolder::clearCaches);
	}

	/**
	 * Closes this service: every validation run it handed out and that is still open is
	 * {@link MarkdownValidationRun#cancel() cancelled} and closed, and afterwards every part of the
	 * service that is {@link AutoCloseable} is closed, whether it was handed to the builder or
	 * created by the service: the validators first, then the check asking an address whether it
	 * is there, then the resolvers, which the validators use, and finally every part handed over
	 * with {@link Builder#withPartToClose(AutoCloseable)}.
	 * 
	 * <p>A closed service does nothing any more: every method of it but this one raises an
	 * {@link IllegalStateException}. Closing a closed service does nothing. A part handed to the
	 * builder twice is closed twice, so its <code>close()</code> is expected to do nothing the
	 * second time, as {@link java.io.Closeable#close()} demands.</p>
	 * 
	 * <p>Every part is closed even if closing another one failed. The first failure is raised
	 * afterwards, carrying the later ones as suppressed; a failure that is not a
	 * {@link RuntimeException} is wrapped into an {@link IllegalStateException}.</p>
	 * 
	 * <p>Close a service from a thread that does no work of a run the service handed out:
	 * closing a run waits for the work it started.</p>
	 */
	@Override
	public void close() {
		if (!this.closed.compareAndSet(false, true)) {
			return;
		}

		List<MarkdownValidationRun> runs = this.openRuns.stream()
				.filter(run -> !run.isClosed())
				.toList();
		runs.forEach(MarkdownValidationRun::cancel);
		runs.forEach(MarkdownValidationRun::close);
		this.openRuns.clear();

		List<Object> parts = new ArrayList<>(this.uriValidators);
		parts.addAll(this.anchorValidators);
		parts.add(this.uriReachabilityChecker);
		parts.add(this.resourceResolvers);
		parts.addAll(this.partsToClose);

		RuntimeException firstFailure = null;
		for (Object part : parts) {
			if (part instanceof AutoCloseable closeablePart) {
				try {
					closeablePart.close();
				} catch (Exception failure) {
					RuntimeException closingFailed = failure instanceof RuntimeException runtimeFailure
							? runtimeFailure
							: new IllegalStateException("A part of the service could not be closed.", failure);
					if (firstFailure == null) {
						firstFailure = closingFailed;
					} else {
						firstFailure.addSuppressed(closingFailed);
					}
				}
			}
		}
		if (firstFailure != null) {
			throw firstFailure;
		}
	}

	private void requireOpen() {
		if (this.closed.get()) {
			throw new IllegalStateException("The service was closed and does nothing any more.");
		}
	}

	/**
	 * Puts the validators this library ships behind the ones a caller registered, so that a caller
	 * knowing a target better answers for it first. What a web address has to look like is said
	 * either way, because reading the target text asks nobody; whether an address is there is only
	 * asked where a caller said that addresses may be asked about at all. A scheme nobody knows is
	 * reported either way as well, because saying so costs nothing.
	 * 
	 * <p>The two validators about web addresses claim targets that exclude each other &mdash; one
	 * a text meant as an address and readable as none, the other an address that can be read
	 * &mdash; so the order between them says nothing, and neither of them keeps a target from the
	 * other.</p>
	 */
	private static List<UriValidator> withShippedValidators(List<UriValidator> registeredValidators,
			UriReachabilityChecker uriReachabilityChecker) {

		List<UriValidator> validatorsAskedInOrder = new ArrayList<>(registeredValidators);
		validatorsAskedInOrder.add(new HttpUriSyntaxValidator());
		if (uriReachabilityChecker != null) {
			validatorsAskedInOrder.add(new DefaultHttpUriReachabilityValidator());
		}
		validatorsAskedInOrder.add(new UnknownSchemeUriValidator());

		return List.copyOf(validatorsAskedInOrder);
	}

	/**
	 * Puts the anchor validator this library ships behind the ones a caller registered, so that a
	 * caller knowing a target better answers for it first. The shipped one looks into a Markdown
	 * file and asks the parser of this service which file that is.
	 */
	private static List<AnchorValidator> withShippedAnchorValidators(
			List<AnchorValidator> registeredValidators, MarkdownParserAndHtmlRenderer parserAndRenderer) {

		List<AnchorValidator> validatorsAskedInOrder = new ArrayList<>(registeredValidators);
		validatorsAskedInOrder.add(
				new MarkdownSectionAnchorValidator(parserAndRenderer.getMarkdownFileExtensions()));

		return List.copyOf(validatorsAskedInOrder);
	}

	/**
	 * Tells which check this service asks whether an address is there.
	 * 
	 * @return the check, or {@link Optional#empty()} if no address is asked about at all
	 */
	Optional<UriReachabilityChecker> getUriReachabilityChecker() {
		return Optional.ofNullable(this.uriReachabilityChecker);
	}

	/**
	 * Names the Graphviz <code>dot</code> executable PlantUML runs to lay a diagram out.
	 * 
	 * <p>This is a setting of the machine rather than of a service: PlantUML keeps it once for the
	 * whole process, so it applies to every diagram rendered afterwards, no matter which service
	 * renders it. That is why it is said here and not on a builder, which would promise a scope
	 * that does not exist.</p>
	 * 
	 * <p>What is named here wins over the <code>GRAPHVIZ_DOT</code> system property and over the
	 * environment variable of that name, so that an application offering its user a setting can
	 * let the user's choice win over what the machine happens to say. Where nobody names one, a
	 * service built afterwards takes the place Graphviz is usually installed at on the operating
	 * system it runs on, and where nothing is there either, PlantUML falls back to the Graphviz it
	 * carries inside itself, which lays a graph out differently than an installed one does.</p>
	 * 
	 * @param dotExecutablePath the path of the executable, which must name an existing file that
	 *                          can be run; <code>null</code> or blank takes the name back
	 * @throws IllegalArgumentException if the given path names nothing that can be run
	 */
	public static void setDotExecutable(String dotExecutablePath) {
		PlantUmlSettings.setDotExecutable(dotExecutablePath);
	}

	/**
	 * Tells which Graphviz <code>dot</code> executable PlantUML runs, as far as anybody named one.
	 * 
	 * @return the path of the executable, or {@link Optional#empty()} where nobody named one
	 */
	public static Optional<String> getDotExecutable() {
		return Optional.ofNullable(PlantUmlSettings.getDotExecutable());
	}

	/**
	 * Sets the security profile PlantUML applies, which decides whether a diagram may read a file
	 * of the machine it runs on and whether it may read an address.
	 * 
	 * <p>The choice belongs to whoever runs this service and it is not one that may be made in
	 * passing: {@link SecurityProfile#INSECURE} lets a diagram read any file of the machine, which
	 * is what an editor working on the files of its user wants and what a server rendering a
	 * document somebody sent it must never do. Where nothing is said here, the profile PlantUML
	 * chooses itself applies, so this library never raises it quietly.</p>
	 * 
	 * <p>PlantUML reads its profile once and keeps it for the rest of the process, so this has to
	 * be said before the first diagram is rendered.</p>
	 * 
	 * @param profile the profile to apply, must not be <code>null</code>
	 * @throws IllegalStateException if PlantUML already read a different profile
	 */
	public static void setPlantUmlSecurityProfile(SecurityProfile profile) {
		PlantUmlSettings.setSecurityProfile(profile);
	}

	/**
	 * Tells the security profile PlantUML applies, reading it where it was not read yet, so that
	 * it cannot be changed afterwards.
	 * 
	 * @return the profile that applies, never <code>null</code>
	 */
	public static SecurityProfile getPlantUmlSecurityProfile() {
		return PlantUmlSettings.getSecurityProfile();
	}

	/**
	 * Sets the addresses a diagram may read, replacing whatever was allowed before.
	 * 
	 * <p>They only have an effect under the security profile {@link SecurityProfile#ALLOWLIST},
	 * where a diagram may read the addresses named here and no other.</p>
	 * 
	 * @param urls the addresses a diagram may read, must not be <code>null</code>
	 */
	public static void setPlantUmlUrlAllowList(List<String> urls) {
		PlantUmlSettings.setUrlAllowList(urls);
	}

	/**
	 * Tells which addresses a diagram may read, as far as anybody allowed one.
	 * 
	 * @return the allowed addresses in the order they were allowed in, never <code>null</code>
	 */
	public static List<String> getPlantUmlUrlAllowList() {
		return PlantUmlSettings.getUrlAllowList();
	}

	/**
	 * Names the place Graphviz is usually installed at, so that a diagram is laid out by the
	 * Graphviz of the machine rather than by the one PlantUML carries inside itself. Whatever
	 * anybody named before stays, and a place nothing is installed at is no reason to complain:
	 * PlantUML then renders as it did before.
	 */
	private static void useTheUsualDotExecutableWhereNobodyNamedOne() {
		if (PlantUmlSettings.getDotExecutable() != null) {
			return;
		}

		String usualPath = usualDotExecutablePath();
		if (usualPath == null) {
			return;
		}

		File executable = new File(usualPath);
		if (executable.isFile() && executable.canExecute()) {
			PlantUmlSettings.setDotExecutable(usualPath);
		}
	}

	/**
	 * Tells where Graphviz is usually installed on the operating system this runs on, whether
	 * anything is installed there or not.
	 * 
	 * @return the path, or <code>null</code> on an operating system this library knows no usual
	 *         place of, where PlantUML decides alone
	 */
	static String usualDotExecutablePath() {
		String operatingSystem = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
		if (operatingSystem.startsWith("windows")) {
			return "C:\\Program Files\\Graphviz\\bin\\dot.exe";
		}
		if (operatingSystem.startsWith("mac")) {
			return "/usr/local/bin/dot";
		}
		if (operatingSystem.contains("nix") || operatingSystem.contains("nux")
				|| operatingSystem.contains("aix")) {
			return "/usr/bin/dot";
		}
		return null;
	}

	/**
	 * Creates a builder for a service with a customized Markdown parser and HTML renderer, which
	 * does not ask any address a document names whether it is there.
	 * 
	 * <p>A document naming a web address is read and validated without a network, and an address
	 * leading nowhere stays unreported, because asking costs time and a network, which is nothing
	 * a caller should pay without saying so. Whoever wants the addresses asked about starts from
	 * {@link #builderCheckingUriReachability()} or says
	 * {@link Builder#withUriReachabilityCheck()} here.</p>
	 * 
	 * @return a new builder, never <code>null</code>
	 */
	public static Builder builderNotCheckingUriReachability() {
		return new Builder();
	}

	/**
	 * Creates a builder for a service with a customized Markdown parser and HTML renderer, which
	 * asks every address a document names whether it is there.
	 * 
	 * <p>This is {@link #builderNotCheckingUriReachability()} plus
	 * {@link Builder#withUriReachabilityCheck()}, so the shipped check gives an address the times
	 * it defaults to and remembers every answer. A caller needing other times, or a check of its
	 * own, starts from the other builder and says so there.</p>
	 * 
	 * <p>A service built from here needs a network and takes the time an address takes, so a
	 * caller that may run without one, e.g. a test, starts from
	 * {@link #builderNotCheckingUriReachability()} instead.</p>
	 * 
	 * @return a new builder, never <code>null</code>
	 */
	public static Builder builderCheckingUriReachability() {
		return new Builder().withUriReachabilityCheck();
	}

	/**
	 * Reads the given Markdown source code and parses it, i.e. creates the source code's
	 * abstract syntax tree representation, a so called {@link Document}.
	 * 
	 * <p>The parsed document does not know where it came from, hence everything it refers to stays
	 * unresolved. Use {@link #parseMarkdown(String, Resource)} whenever the origin is known.</p>
	 * 
	 * @param markdownSourceCode the Markdown source code to be parsed
	 * @return the parsed abstract syntax tree's root, never <code>null</code>
	 * @see MarkdownParserAndHtmlRenderer#parseMarkdown(String)
	 * @throws IllegalStateException if the service was closed
	 */
	public Document parseMarkdown(String markdownSourceCode) {
		requireOpen();
		return this.parserAndRenderer.parseMarkdown(markdownSourceCode);
	}

	/**
	 * Reads the given Markdown source code and parses it, i.e. creates the source code's
	 * abstract syntax tree representation, a so called {@link Document}, which remembers the
	 * resource the source code came from.
	 * 
	 * @param markdownSourceCode the Markdown source code to be parsed
	 * @param documentResource the resource the source code came from, must not be <code>null</code>,
	 *                         pass {@link UnresolvedResource#UNKNOWN_DOCUMENT} if it is unknown
	 * @return the parsed abstract syntax tree's root, never <code>null</code>
	 * @throws IllegalArgumentException if the given resource is <code>null</code>
	 * @see MarkdownParserAndHtmlRenderer#parseMarkdown(String, Resource)
	 * @throws IllegalStateException if the service was closed
	 */
	public Document parseMarkdown(String markdownSourceCode, Resource documentResource) {
		requireOpen();
		return this.parserAndRenderer.parseMarkdown(markdownSourceCode, documentResource);
	}

	/**
	 * Translates the given abstract syntax tree (with the given {@link Node} as root) to HTML source code.
	 * 
	 * @param markdownAstNode the root of the abstract syntax tree to be translated to HTML code
	 * @return the resulting HTML source code
	 * @see MarkdownParserAndHtmlRenderer#renderHtml(Node)
	 * @throws IllegalStateException if the service was closed
	 */
	public String renderHtml(Node markdownAstNode) {
		requireOpen();
		return this.parserAndRenderer.renderHtml(markdownAstNode);
	}

	/**
	 * Convenience method for parsing Markdown source code and then translating it to HTML.
	 * 
	 * @param markdownSourceCode the Markdown source code to be parsed and translated to HTML
	 * @return the resulting HTML source code
	 * @see MarkdownParserAndHtmlRenderer#parseMarkdownAndRenderHtml(String)
	 * @throws IllegalStateException if the service was closed
	 */
	public String parseMarkdownAndRenderHtml(String markdownSourceCode) {
		requireOpen();
		return this.parserAndRenderer.parseMarkdownAndRenderHtml(markdownSourceCode);
	}

	/**
	 * Convenience method for parsing Markdown source code that came from the given resource
	 * and then translating it to HTML.
	 * 
	 * @param markdownSourceCode the Markdown source code to be parsed and translated to HTML
	 * @param documentResource the resource the source code came from, must not be <code>null</code>,
	 *                         pass {@link UnresolvedResource#UNKNOWN_DOCUMENT} if it is unknown
	 * @return the resulting HTML source code
	 * @throws IllegalArgumentException if the given resource is <code>null</code>
	 * @see MarkdownParserAndHtmlRenderer#parseMarkdownAndRenderHtml(String, Resource)
	 * @throws IllegalStateException if the service was closed
	 */
	public String parseMarkdownAndRenderHtml(String markdownSourceCode, Resource documentResource) {
		requireOpen();
		return this.parserAndRenderer.parseMarkdownAndRenderHtml(markdownSourceCode, documentResource);
	}

	/**
	 * Convenience method for parsing Markdown source code that came from the given resource
	 * and then translating it to HTML, optionally in dark mode, in which PlantUML diagrams
	 * are rendered with PlantUML's dark theme.
	 * 
	 * @param markdownSourceCode the Markdown source code to be parsed and translated to HTML
	 * @param documentResource the resource the source code came from, must not be <code>null</code>,
	 *                         pass {@link UnresolvedResource#UNKNOWN_DOCUMENT} if it is unknown
	 * @param darkMode <code>true</code> to render for a dark background, <code>false</code> for a light one
	 * @return the resulting HTML source code
	 * @throws IllegalArgumentException if the given resource is <code>null</code>
	 * @see MarkdownParserAndHtmlRenderer#parseMarkdownAndRenderHtml(String, Resource, boolean)
	 * @throws IllegalStateException if the service was closed
	 */
	public String parseMarkdownAndRenderHtml(String markdownSourceCode, Resource documentResource,
			boolean darkMode) {
		requireOpen();
		return this.parserAndRenderer.parseMarkdownAndRenderHtml(markdownSourceCode, documentResource, darkMode);
	}

	/**
	 * Checks the given parsed Markdown document and reports the problems found in it, e.g. links
	 * that cannot be resolved.
	 * 
	 * <p>Everything the document refers to is resolved relative to the resource the document came
	 * from, i.e. the one given when it was parsed. A document of unknown origin resolves nothing,
	 * and every reference of it is reported as a problem of its own.</p>
	 * 
	 * <p>The returned issues are ordered by their start offset, so that two validation runs over
	 * equal source code return equal lists.</p>
	 * 
	 * @param markdownDocument the parsed Markdown document to be checked, must not be <code>null</code>
	 * @return the problems found, ordered by start offset, empty if there are none,
	 *         never <code>null</code> and not modifiable
	 * @throws IllegalArgumentException if the given document is <code>null</code>
	 * @throws IllegalStateException if the service was closed
	 */
	public List<ValidationIssue> validateMarkdown(Document markdownDocument) {
		requireOpen();
		return validateInOneRun(markdownDocument);
	}

	/**
	 * Convenience method parsing the given Markdown source code of unknown origin and checking it.
	 * 
	 * @param markdownSourceCode the Markdown source code to be checked, must not be <code>null</code>
	 * @return the problems found, ordered by start offset, empty if there are none,
	 *         never <code>null</code> and not modifiable
	 * @throws IllegalArgumentException if the given source code is <code>null</code>
	 * @see #validateMarkdown(Document)
	 * @throws IllegalStateException if the service was closed
	 */
	public List<ValidationIssue> validateMarkdown(String markdownSourceCode) {
		if (markdownSourceCode == null) {
			throw new IllegalArgumentException("Argument must not be null.");
		}
		return validateInOneRun(parseMarkdown(markdownSourceCode));
	}

	/**
	 * Convenience method parsing the given Markdown source code that came from the given resource
	 * and checking it.
	 * 
	 * @param markdownSourceCode the Markdown source code to be checked, must not be <code>null</code>
	 * @param documentResource the resource the source code came from, must not be <code>null</code>,
	 *                         pass {@link UnresolvedResource#UNKNOWN_DOCUMENT} if it is unknown
	 * @return the problems found, ordered by start offset, empty if there are none,
	 *         never <code>null</code> and not modifiable
	 * @throws IllegalArgumentException if one of the arguments is <code>null</code>
	 * @see #validateMarkdown(Document)
	 * @throws IllegalStateException if the service was closed
	 */
	public List<ValidationIssue> validateMarkdown(String markdownSourceCode, Resource documentResource) {
		if (markdownSourceCode == null) {
			throw new IllegalArgumentException("Argument must not be null.");
		}
		return validateInOneRun(parseMarkdown(markdownSourceCode, documentResource));
	}

	/**
	 * Checks the given parsed Markdown document without waiting for the answers of the checks that
	 * have to ask something slow, e.g. a web address.
	 * 
	 * <p>The document is walked before this method returns, so it must not be changed until the
	 * promised findings have arrived. Everything that is asked over the network is asked while the
	 * walk goes on, and the promise is kept once the last answer is there.</p>
	 * 
	 * <p>The promised findings are ordered by their start offset, just like those of
	 * {@link #validateMarkdown(Document)}, so that two runs over equal source code promise equal
	 * lists.</p>
	 * 
	 * @param markdownDocument the parsed Markdown document to be checked, must not be <code>null</code>
	 * @return the promise of the problems found, ordered by start offset, empty if there are none,
	 *         never <code>null</code> and not modifiable
	 * @throws IllegalArgumentException if the given document is <code>null</code>
	 * @throws IllegalStateException if the service was closed
	 */
	public CompletableFuture<List<ValidationIssue>> validateMarkdownAsync(Document markdownDocument) {
		requireOpen();
		return validateInOneRunAsync(markdownDocument);
	}

	/**
	 * Convenience method parsing the given Markdown source code of unknown origin and checking it
	 * without waiting for the slow checks.
	 * 
	 * @param markdownSourceCode the Markdown source code to be checked, must not be <code>null</code>
	 * @return the promise of the problems found, ordered by start offset, empty if there are none,
	 *         never <code>null</code> and not modifiable
	 * @throws IllegalArgumentException if the given source code is <code>null</code>
	 * @see #validateMarkdownAsync(Document)
	 * @throws IllegalStateException if the service was closed
	 */
	public CompletableFuture<List<ValidationIssue>> validateMarkdownAsync(String markdownSourceCode) {
		if (markdownSourceCode == null) {
			throw new IllegalArgumentException("Argument must not be null.");
		}
		return validateInOneRunAsync(parseMarkdown(markdownSourceCode));
	}

	/**
	 * Convenience method parsing the given Markdown source code that came from the given resource
	 * and checking it without waiting for the slow checks.
	 * 
	 * @param markdownSourceCode the Markdown source code to be checked, must not be <code>null</code>
	 * @param documentResource the resource the source code came from, must not be <code>null</code>,
	 *                         pass {@link UnresolvedResource#UNKNOWN_DOCUMENT} if it is unknown
	 * @return the promise of the problems found, ordered by start offset, empty if there are none,
	 *         never <code>null</code> and not modifiable
	 * @throws IllegalArgumentException if one of the arguments is <code>null</code>
	 * @see #validateMarkdownAsync(Document)
	 * @throws IllegalStateException if the service was closed
	 */
	public CompletableFuture<List<ValidationIssue>> validateMarkdownAsync(String markdownSourceCode,
			Resource documentResource) {
		if (markdownSourceCode == null) {
			throw new IllegalArgumentException("Argument must not be null.");
		}
		return validateInOneRunAsync(parseMarkdown(markdownSourceCode, documentResource));
	}

	/**
	 * Creates a validation run, which checks one document or several, reading and parsing every
	 * resource the documents refer to at most once.
	 * 
	 * <p>Checking several documents in one run is what makes a run worth it: a document many others
	 * point into is read and parsed once for all of them, not once for each. Nothing a run read is
	 * kept for the next one, so a file changed in between is read anew by the next run. Each of the
	 * methods {@link #validateMarkdown(Document)} and {@link #validateMarkdownAsync(Document)} checks
	 * its document in a run of its own.</p>
	 * 
	 * <pre>
	 * try (MarkdownValidationRun run = service.createValidationRun()) {
	 *     for (Resource resource : resources) {
	 *         findings.put(resource, run.validate(resource.readAllContents(), resource));
	 *     }
	 * }
	 * </pre>
	 * 
	 * <p>A folder tree is walked by the run's {@link MarkdownValidationRun#validateTree(java.nio.file.Path)}
	 * with the {@link #resourceFilter() service's filter}.</p>
	 * 
	 * @return a new run, never <code>null</code>, to be closed by the caller
	 * @see MarkdownValidationRun
	 * @throws IllegalStateException if the service was closed
	 */
	public MarkdownValidationRun createValidationRun() {
		return createValidationRun(this.resourceFilter);
	}

	/**
	 * Does what {@link #createValidationRun()} does, with the given filter instead of the
	 * service's deciding which folders a walk of the run enters and which files it validates.
	 * 
	 * @param resourceFilter the filter of the run's walks, must not be <code>null</code>; adapt
	 *                       the service's with {@link DefaultMarkdownValidationResourcesFilter#toBuilder()}
	 *                       if it is one
	 * @return a new run, never <code>null</code>, to be closed by the caller
	 * @throws IllegalArgumentException if the filter is <code>null</code>
	 * @throws IllegalStateException if the service was closed
	 */
	public MarkdownValidationRun createValidationRun(ResourceFilter resourceFilter) {
		requireOpen();
		if (resourceFilter == null) {
			throw new IllegalArgumentException("Argument must not be null.");
		}
		this.openRuns.removeIf(MarkdownValidationRun::isClosed);

		MarkdownValidationRun run = this.validation.createRun(this.uriReachabilityChecker,
				this.unsavedContents.readerOfContentsSnapshot(), resourceFilter,
				this.maxNumberOfDocumentsValidatedInParallel);
		this.openRuns.add(run);
		// remembered before the service is asked again whether it was closed, so that closing
		// either sees this run and closes it, or this check sees that the service was closed
		if (this.closed.get()) {
			run.cancel();
			run.close();
			throw new IllegalStateException("The service was closed and does nothing any more.");
		}
		return run;
	}

	/**
	 * Answers the filter deciding which folders a walk of a validation run enters and which files
	 * it validates, unless a run or a walk is given another one.
	 * 
	 * @return the service's filter, never <code>null</code>
	 * @throws IllegalStateException if the service was closed
	 * @see Builder#withResourceFilter(ResourceFilter)
	 */
	public ResourceFilter resourceFilter() {
		requireOpen();
		return this.resourceFilter;
	}

	/**
	 * Says that the given resource contains the given text rather than what it contains where it
	 * is stored, e.g. because an editor holds the text and its user did not save it yet.
	 * 
	 * <p>Until the contents are {@link #dropUnsavedContents(Resource) dropped} or replaced by the
	 * next ones put for the same resource, every rendering and every validation run created
	 * afterwards reads the resource as the given text, wherever a document refers to it. A run
	 * created before goes on reading the contents it started with, so that it checks one state of
	 * every file; an editor cancels such a run and creates the next one. Putting the contents of a
	 * resource that does not exist where it is stored does not make it exist: a link to it is still
	 * reported as broken.</p>
	 * 
	 * <p>The contents are kept until they are dropped, however long that is; nothing forgets them on
	 * its own.</p>
	 * 
	 * @param resource the resource the contents are meant for, must not be <code>null</code>, must
	 *                 not be an {@link UnresolvedResource} and must have a
	 *                 resolved path
	 * @param contents what the resource is to be read as, must not be <code>null</code>
	 * @throws IllegalArgumentException if an argument is <code>null</code>, or if the resource is
	 *                                  unresolved or has no resolved path
	 * @throws IllegalStateException if the service was closed
	 */
	public void putUnsavedContents(Resource resource, String contents) {
		requireOpen();
		this.unsavedContents.put(resource, contents);
	}

	/**
	 * Lets go of the contents {@link #putUnsavedContents(Resource, String) put} for the given
	 * resource, e.g. because the editor holding them saved them or was closed, so that the resource
	 * is read as it is stored again. Dropping a resource nothing was put for changes nothing.
	 * 
	 * @param resource the resource whose contents were put, must not be <code>null</code>, must not
	 *                 be an {@link UnresolvedResource} and must have a
	 *                 resolved path
	 * @throws IllegalArgumentException if the given resource is <code>null</code>, unresolved or has
	 *                                  no resolved path
	 * @throws IllegalStateException if the service was closed
	 */
	public void dropUnsavedContents(Resource resource) {
		requireOpen();
		this.unsavedContents.drop(resource);
	}

	private List<ValidationIssue> validateInOneRun(Document markdownDocument) {
		try (MarkdownValidationRun run = createValidationRun()) {
			return waitFor(run.validate(markdownDocument));
		}
	}

	/**
	 * Checks the given document in a run of its own, which is closed once the findings are there.
	 * 
	 * <p>The run is closed on a thread of its own: closing waits for the findings of the run, and
	 * the thread completing them must not be the one waiting. A caller cancelling the promise
	 * cancels the run, which stops what is still being asked.</p>
	 */
	private CompletableFuture<List<ValidationIssue>> validateInOneRunAsync(Document markdownDocument) {
		MarkdownValidationRun run = createValidationRun();
		CompletableFuture<List<ValidationIssue>> promisedIssues;
		try {
			promisedIssues = run.validate(markdownDocument);
		} catch (RuntimeException | Error failure) {
			run.close();
			throw failure;
		}
		promisedIssues.whenComplete((issues, failure) -> {
			if (promisedIssues.isCancelled()) {
				run.cancel();
			}
			Thread.startVirtualThread(run::close);
		});
		return promisedIssues;
	}

	/**
	 * Waits for the promised findings and hands them over.
	 * 
	 * <p>What a check failed with is handed on as it was thrown, rather than wrapped in what
	 * waiting for a promise says about a broken one, so that a caller sees the failure of the check
	 * and not the failure of the waiting.</p>
	 */
	private static List<ValidationIssue> waitFor(CompletableFuture<List<ValidationIssue>> promisedIssues) {
		try {
			return promisedIssues.join();
		} catch (CompletionException waitingFailed) {
			switch (waitingFailed.getCause()) {
				case RuntimeException failure -> throw failure;
				case Error failure -> throw failure;
				case null, default -> throw waitingFailed;
			}
		}
	}

	/**
	 * Builder for a {@link MarkdownService} with a customized Markdown parser and HTML renderer.
	 * 
	 * <p>All customizations are applied in the order in which they are registered here,
	 * i.e. later customizations override earlier ones. They are applied on top of the default
	 * configuration, so they also override the defaults.</p>
	 * 
	 * @see MarkdownParserAndHtmlRenderer.Builder
	 */
	public static final class Builder {

		private final MarkdownParserAndHtmlRenderer.Builder parserAndRendererBuilder =
				MarkdownParserAndHtmlRenderer.builder();

		private RelativePathResourceResolver relativePathResolver;

		private final List<UriResolver> uriResolvers = new ArrayList<>();

		private UriReachabilityChecker uriReachabilityChecker;

		/** The times of the shipped check, <code>null</code> unless the shipped check was chosen. */
		private Duration shippedCheckUntilConnected;

		private Duration shippedCheckUntilAnswered;

		private int maxNumberOfParallelNetworkRequests =
				HttpUriReachabilityChecker.DEFAULT_MAX_NUMBER_OF_PARALLEL_NETWORK_REQUESTS;

		private int maxNumberOfParallelNetworkRequestsPerServer =
				HttpUriReachabilityChecker.DEFAULT_MAX_NUMBER_OF_PARALLEL_NETWORK_REQUESTS_PER_SERVER;

		private final List<UriValidator> uriValidators = new ArrayList<>();

		private final List<AnchorValidator> anchorValidators = new ArrayList<>();

		private final List<AutoCloseable> partsToClose = new ArrayList<>();

		private ResourceFilter resourceFilter = defaultResourceFilter();

		private int maxNumberOfDocumentsValidatedInParallel =
				MarkdownValidationRun.DEFAULT_MAX_NUMBER_OF_DOCUMENTS_VALIDATED_IN_PARALLEL;

		private Builder() {
		}

		/**
		 * Resolves everything a Markdown document refers to in the file system of the machine this
		 * code runs on, which is what happens anyway if nothing else is said. Say it to say it.
		 * 
		 * @return this builder for method chaining, never <code>null</code>
		 */
		public Builder withLocalFileSystemResourceResolver() {
			return withRelativePathResourceResolver(new LocalFileSystemResourceResolver());
		}

		/**
		 * Resolves a reference that names no scheme with the given resolver, which says what such
		 * a reference means as seen from the document carrying it &ndash; a file next to that
		 * document, or an address built from the address of that document. There is one such
		 * resolver, so a later call replaces an earlier one.
		 * 
		 * <p>A reference naming a file with the <code>file</code> scheme is handed to the same
		 * resolver, because it is the same file however it is named. A path naming its resource on
		 * its own, on the other hand, reaches no resolver at all: it leads to the resource the
		 * author meant on one machine and nowhere else, and is reported rather than looked
		 * for.</p>
		 * 
		 * <p>A resolver that is {@link AutoCloseable} belongs to the service from now on, which
		 * closes it when it is {@link MarkdownService#close() closed}.</p>
		 * 
		 * @param resolver the resolver of a reference without a scheme, must not be
		 *                 <code>null</code>
		 * @return this builder for method chaining, never <code>null</code>
		 * @throws IllegalArgumentException if the given resolver is <code>null</code>
		 */
		public Builder withRelativePathResourceResolver(RelativePathResourceResolver resolver) {
			if (resolver == null) {
				throw new IllegalArgumentException("Argument must not be null.");
			}
			this.relativePathResolver = resolver;
			return this;
		}

		/**
		 * Adds a resolver for references naming a scheme, e.g. addresses of a version control
		 * system's web interface.
		 * 
		 * <p>Several resolvers may know the same scheme and tell each other apart by the host or by
		 * the beginning of the address, so the one added last that says it is
		 * {@link UriResolver#isResponsibleFor(java.net.URI) responsible} answers for a
		 * reference.</p>
		 * 
		 * <p>A resolver that is {@link AutoCloseable} belongs to the service from now on, which
		 * closes it when it is {@link MarkdownService#close() closed}.</p>
		 * 
		 * @param resolver the resolver to be added, must not be <code>null</code>
		 * @return this builder for method chaining, never <code>null</code>
		 * @throws IllegalArgumentException if the given resolver is <code>null</code>
		 */
		public Builder withUriResolver(UriResolver resolver) {
			if (resolver == null) {
				throw new IllegalArgumentException("Argument must not be null.");
			}
			this.uriResolvers.add(resolver);
			return this;
		}

		/**
		 * Asks the addresses a document names whether they are there, with the shipped check.
		 * 
		 * <p>No address is asked about unless this method,
		 * {@link #withUriReachabilityCheck(Duration, Duration)} or
		 * {@link #withUriReachabilityCheck(UriReachabilityChecker)} is called: asking costs time
		 * and needs a network, which is nothing a caller should pay without saying so. The shipped
		 * check gives an address the times it defaults to, and it remembers every answer, so an
		 * address named by many documents is asked about once. Whoever needs other times says them
		 * with {@link #withUriReachabilityCheck(Duration, Duration)}.</p>
		 * 
		 * <p>Saying this also puts the shipped validator of web addresses to work: from now on a
		 * target beginning with <code>http</code> or <code>https</code> is reported when it cannot
		 * be read as an address, when it does not answer, or when it answers that there is nothing
		 * there.</p>
		 * 
		 * <p>That validator is asked last and only about a target no
		 * {@link #withUriValidator(UriValidator) registered validator} claimed, so a validator
		 * claiming an address keeps it from being asked about at all.</p>
		 * 
		 * @return this builder for method chaining, never <code>null</code>
		 */
		public Builder withUriReachabilityCheck() {
			return withUriReachabilityCheck(HttpUriReachabilityChecker.DEFAULT_CONNECT_TIMEOUT,
					HttpUriReachabilityChecker.DEFAULT_ANSWER_TIMEOUT);
		}

		/**
		 * Asks the addresses a document names whether they are there, with the shipped check, and
		 * gives an address the times said here rather than the ones that check defaults to.
		 * 
		 * <p>Everything {@link #withUriReachabilityCheck()} says holds, only the two times differ.
		 * What is long enough depends on the network the caller sits in and on what its addresses
		 * lead to, so a caller whose addresses are slower, or who wants a dead one given up on
		 * sooner, says so here instead of writing a check of its own.
		 * {@link HttpUriReachabilityChecker#DEFAULT_CONNECT_TIMEOUT} and
		 * {@link HttpUriReachabilityChecker#DEFAULT_ANSWER_TIMEOUT} are there so that changing one
		 * of the two does not mean restating the other.</p>
		 * 
		 * @param untilConnected how long the far side has to accept the connection, must not be
		 *        <code>null</code> and must be longer than nothing
		 * @param untilAnswered how long the far side has to answer, must not be <code>null</code>,
		 *        must be longer than nothing and must not be shorter than
		 *        <code>untilConnected</code>, because connecting is part of answering
		 * @return this builder for method chaining, never <code>null</code>
		 * @throws IllegalArgumentException if one of the arguments is <code>null</code>, if one of
		 *         them is zero or negative, or if the time to answer is shorter than the time to
		 *         connect
		 */
		public Builder withUriReachabilityCheck(Duration untilConnected, Duration untilAnswered) {
			// says at once what is wrong with the times rather than when the service is built
			new HttpUriReachabilityChecker(untilConnected, untilAnswered);

			this.uriReachabilityChecker = null;
			this.shippedCheckUntilConnected = untilConnected;
			this.shippedCheckUntilAnswered = untilAnswered;
			return this;
		}

		/**
		 * Sends no more than the given number of requests to one server at once, where the shipped
		 * check asks whether an address is there.
		 * 
		 * <p>A server takes only so many requests at once on one connection, and the client fails
		 * every request beyond that number, which would report a working address as one that does
		 * not answer. The shipped check therefore makes every further request to the same server
		 * wait until an earlier one is answered, and sends a request refused all the same once more.
		 * The limit belongs to the service, so every validation run shares it. Without this method
		 * the check sends no more than
		 * {@link HttpUriReachabilityChecker#DEFAULT_MAX_NUMBER_OF_PARALLEL_NETWORK_REQUESTS_PER_SERVER}.
		 * The requests to all servers together are limited as well, see
		 * {@link #withMaxNumberOfParallelNetworkRequests(int)}.</p>
		 * 
		 * <p>The number applies only to the shipped check, chosen with
		 * {@link #withUriReachabilityCheck()} or {@link #withUriReachabilityCheck(Duration, Duration)},
		 * in whichever order the two are said. A check given with
		 * {@link #withUriReachabilityCheck(UriReachabilityChecker)} limits its requests itself.</p>
		 * 
		 * @param maxNumberOfParallelNetworkRequestsPerServer how many requests may be on their way
		 *        to one server at once, at least one
		 * @return this builder for method chaining, never <code>null</code>
		 * @throws IllegalArgumentException if the number is less than one
		 */
		public Builder withMaxNumberOfParallelNetworkRequestsPerServer(
				int maxNumberOfParallelNetworkRequestsPerServer) {
			if (maxNumberOfParallelNetworkRequestsPerServer < 1) {
				throw new IllegalArgumentException("At least one request has to be allowed at once, but "
						+ maxNumberOfParallelNetworkRequestsPerServer + " were.");
			}
			this.maxNumberOfParallelNetworkRequestsPerServer = maxNumberOfParallelNetworkRequestsPerServer;
			return this;
		}

		/**
		 * Sends no more than the given number of requests to all servers together at once, where the
		 * shipped check asks whether an address is there.
		 * 
		 * <p>Every open request costs the machine asking a connection or a stream, and a proxy in
		 * between carries all of them, so documents naming many servers must not open as many
		 * requests as the limits per server together allow. How many the machine and the network
		 * take depends on where the service runs, which is why the number can be said here. A
		 * request waits for its turn at its server first, see
		 * {@link #withMaxNumberOfParallelNetworkRequestsPerServer(int)}, and then for its turn among
		 * all servers. The limit belongs to the service, so every validation run shares it. Without
		 * this method the check sends no more than
		 * {@link HttpUriReachabilityChecker#DEFAULT_MAX_NUMBER_OF_PARALLEL_NETWORK_REQUESTS}.</p>
		 * 
		 * <p>Like the limit per server, the number applies only to the shipped check, in whichever
		 * order it is said, and a check given with
		 * {@link #withUriReachabilityCheck(UriReachabilityChecker)} limits its requests itself.</p>
		 * 
		 * @param maxNumberOfParallelNetworkRequests how many requests may be on their way to all
		 *        servers together at once, at least one
		 * @return this builder for method chaining, never <code>null</code>
		 * @throws IllegalArgumentException if the number is less than one
		 */
		public Builder withMaxNumberOfParallelNetworkRequests(int maxNumberOfParallelNetworkRequests) {
			if (maxNumberOfParallelNetworkRequests < 1) {
				throw new IllegalArgumentException("At least one request has to be allowed at once, but "
						+ maxNumberOfParallelNetworkRequests + " were.");
			}
			this.maxNumberOfParallelNetworkRequests = maxNumberOfParallelNetworkRequests;
			return this;
		}

		/**
		 * Lets a walk of a validation run validate no more than the given number of files at once.
		 * 
		 * <p>A walk hands the files it finds to threads of its run, so that reading, parsing and
		 * validating one file does not wait for the files found before it. More threads cost more
		 * memory, and beyond a few of them a walk hardly gets faster, so without this method a walk
		 * validates no more than
		 * {@link MarkdownValidationRun#DEFAULT_MAX_NUMBER_OF_DOCUMENTS_VALIDATED_IN_PARALLEL} files
		 * at once. One validates the files one after another. The findings come in the order the
		 * walk found the files, whatever the number.</p>
		 * 
		 * @param maxNumberOfDocumentsValidatedInParallel how many files a walk validates at once, at
		 *        least one
		 * @return this builder for method chaining, never <code>null</code>
		 * @throws IllegalArgumentException if the number is less than one
		 */
		public Builder withMaxNumberOfDocumentsValidatedInParallel(int maxNumberOfDocumentsValidatedInParallel) {
			if (maxNumberOfDocumentsValidatedInParallel < 1) {
				throw new IllegalArgumentException("At least one file has to be validated at once, but "
						+ maxNumberOfDocumentsValidatedInParallel + " were.");
			}
			this.maxNumberOfDocumentsValidatedInParallel = maxNumberOfDocumentsValidatedInParallel;
			return this;
		}

		/**
		 * Asks the addresses a document names whether they are there, with the given check, e.g.
		 * one going through a proxy, one asking a service instead of the address itself, or one a
		 * test answers for.
		 * 
		 * <p>There is one such check, so a later call replaces an earlier one. Every validation run
		 * opens it for itself and asks through what it opened, so the check is opened from several
		 * threads at once and asked for the same address again and again; it has to bear the former
		 * and is expected to remember an answer rather than to ask again.</p>
		 * 
		 * <p>Saying this also puts the shipped validator of web addresses to work, the same way
		 * {@link #withUriReachabilityCheck()} does, and that validator is asked only about a target
		 * no {@link #withUriValidator(UriValidator) registered validator} claimed.</p>
		 * 
		 * <p>A check that is {@link AutoCloseable} belongs to the service from now on, which
		 * closes it when it is {@link MarkdownService#close() closed}.</p>
		 * 
		 * @param checker the check to be used, must not be <code>null</code>
		 * @return this builder for method chaining, never <code>null</code>
		 * @throws IllegalArgumentException if the given check is <code>null</code>
		 */
		public Builder withUriReachabilityCheck(UriReachabilityChecker checker) {
			if (checker == null) {
				throw new IllegalArgumentException("Argument must not be null.");
			}
			this.uriReachabilityChecker = checker;
			this.shippedCheckUntilConnected = null;
			this.shippedCheckUntilAnswered = null;
			return this;
		}

		/**
		 * Adds a validator for targets naming a scheme, e.g. one checking the addresses of an
		 * issue tracker.
		 * 
		 * <p>Several validators may know the same scheme and tell each other apart by the host or
		 * by the beginning of the address, so the one added last that says it is
		 * {@link UriValidator#isResponsibleFor(UriTarget) responsible} answers for a target, and it
		 * answers alone. A target naming a scheme this library knows and no validator claims is left
		 * alone; a target naming a scheme nobody knows is reported, because nothing would ever look
		 * at it.</p>
		 * 
		 * <p>A validator added here is asked before the shipped validator of web addresses, so
		 * claiming an address keeps it from being asked whether it is there
		 * ({@link #withUriReachabilityCheck()}), whether the validator reports anything about it or
		 * not.</p>
		 * 
		 * <p>A validator that is {@link AutoCloseable} belongs to the service from now on, which
		 * closes it when it is {@link MarkdownService#close() closed}.</p>
		 * 
		 * @param validator the validator to be added, must not be <code>null</code>
		 * @return this builder for method chaining, never <code>null</code>
		 * @throws IllegalArgumentException if the given validator is <code>null</code>
		 */
		public Builder withUriValidator(UriValidator validator) {
			if (validator == null) {
				throw new IllegalArgumentException("Argument must not be null.");
			}
			this.uriValidators.add(validator);
			return this;
		}

		/**
		 * Adds a validator for what a link names inside its target, e.g. one finding a method in a
		 * source file.
		 * 
		 * <p>Several validators may answer for the same kind of target and tell each other apart by
		 * the path, so the one added last that says it is
		 * {@link AnchorValidator#isResponsibleFor(AnchorTarget) responsible} answers for a target,
		 * and it answers alone. Looking into a Markdown file is what this library ships, so a
		 * validator added here is asked before that one. A target no validator claims is reported,
		 * because nothing would ever look at what the link names.</p>
		 * 
		 * <p>A validator that is {@link AutoCloseable} belongs to the service from now on, which
		 * closes it when it is {@link MarkdownService#close() closed}.</p>
		 * 
		 * @param validator the validator to be added, must not be <code>null</code>
		 * @return this builder for method chaining, never <code>null</code>
		 * @throws IllegalArgumentException if the given validator is <code>null</code>
		 */
		public Builder withAnchorValidator(AnchorValidator validator) {
			if (validator == null) {
				throw new IllegalArgumentException("Argument must not be null.");
			}
			this.anchorValidators.add(validator);
			return this;
		}

		/**
		 * Hands the service something to close when the service is
		 * {@link MarkdownService#close() closed}, e.g. a client that several validators ask and
		 * none of them owns. It belongs to the service from now on.
		 * 
		 * <p>The parts handed over here are closed after the validators, the check and the
		 * resolvers, which may use them, in the order they were handed over.</p>
		 * 
		 * @param part the part to be closed with the service, must not be <code>null</code>
		 * @return this builder for method chaining, never <code>null</code>
		 * @throws IllegalArgumentException if the given part is <code>null</code>
		 */
		public Builder withPartToClose(AutoCloseable part) {
			if (part == null) {
				throw new IllegalArgumentException("Argument must not be null.");
			}
			this.partsToClose.add(part);
			return this;
		}

		/**
		 * Sets the filter deciding which folders a walk of a validation run enters and which files
		 * it validates, replacing the one set before. The default skips symbolic links, i.e. does
		 * not follow them, and nothing else; see
		 * {@link DefaultMarkdownValidationResourcesFilter#builderWithDefaults()}.
		 * 
		 * @param filter the service's filter, must not be <code>null</code>
		 * @return this builder for method chaining, never <code>null</code>
		 * @throws IllegalArgumentException if the given filter is <code>null</code>
		 */
		public Builder withResourceFilter(ResourceFilter filter) {
			if (filter == null) {
				throw new IllegalArgumentException("Argument must not be null.");
			}
			this.resourceFilter = filter;
			return this;
		}

		/**
		 * Adds the given flexmark extension to the extensions already configured,
		 * i.e. it does not replace or remove any of the default extensions.
		 * 
		 * @param extension the flexmark extension to be added, must not be <code>null</code>
		 * @return this builder for method chaining, never <code>null</code>
		 * @see MarkdownParserAndHtmlRenderer.Builder#withExtension(Extension)
		 */
		public Builder withExtension(Extension extension) {
			this.parserAndRendererBuilder.withExtension(extension);
			return this;
		}

		/**
		 * Sets the given flexmark option value.
		 * 
		 * @param <T> the option value's type
		 * @param key the flexmark data key of the option to be set, must not be <code>null</code>
		 * @param value the option's value, must not be <code>null</code>
		 * @return this builder for method chaining, never <code>null</code>
		 * @see MarkdownParserAndHtmlRenderer.Builder#withOption(DataKey, Object)
		 */
		public <T> Builder withOption(DataKey<T> key, T value) {
			this.parserAndRendererBuilder.withOption(key, value);
			return this;
		}

		/**
		 * Sets the given flexmark option value which may be <code>null</code>.
		 * 
		 * @param <T> the option value's type
		 * @param key the flexmark data key of the option to be set, must not be <code>null</code>
		 * @param value the option's value, may be <code>null</code>
		 * @return this builder for method chaining, never <code>null</code>
		 * @see MarkdownParserAndHtmlRenderer.Builder#withOption(NullableDataKey, Object)
		 */
		public <T> Builder withOption(NullableDataKey<T> key, T value) {
			this.parserAndRendererBuilder.withOption(key, value);
			return this;
		}

		/**
		 * Adds the given customization, i.e. arbitrary changes to the parser's and renderer's options.
		 * This is the generic extension point for customizations contributed by other components,
		 * e.g. Eclipse plug-in extensions or dependency injection beans.
		 * 
		 * @param customization the customization to be applied, must not be <code>null</code>
		 * @return this builder for method chaining, never <code>null</code>
		 * @see MarkdownParserAndHtmlRenderer.Builder#withCustomization(MarkdownCustomization)
		 */
		public Builder withCustomization(MarkdownCustomization customization) {
			this.parserAndRendererBuilder.withCustomization(customization);
			return this;
		}

		/**
		 * Creates the service with the customized Markdown parser and HTML renderer.
		 * 
		 * @return the newly created service, never <code>null</code>
		 */
		public MarkdownService build() {
			RelativePathResourceResolver pathResolver = this.relativePathResolver != null
					? this.relativePathResolver
					: new LocalFileSystemResourceResolver();

			List<UriResolver> allUriResolvers = new ArrayList<>();
			allUriResolvers.add(new FileSchemeUriResolver(pathResolver));
			allUriResolvers.addAll(this.uriResolvers);

			ResourceResolverRegistry resolvers =
					new ResourceResolverRegistry(pathResolver, allUriResolvers);

			this.parserAndRendererBuilder.withRelativePathResourceResolver(pathResolver);

			UnsavedResourceContents unsavedContents = new UnsavedResourceContents();
			this.parserAndRendererBuilder.withResourceContentsReader(unsavedContents.readerOfCurrentContents());

			// the validator registered last is asked first, so that a validator answering for a
			// few addresses can be put in front of one answering for all of them
			List<UriValidator> validatorsAskedInOrder = new ArrayList<>(this.uriValidators);
			Collections.reverse(validatorsAskedInOrder);

			List<AnchorValidator> anchorValidatorsAskedInOrder = new ArrayList<>(this.anchorValidators);
			Collections.reverse(anchorValidatorsAskedInOrder);

			UriReachabilityChecker reachabilityChecker = this.shippedCheckUntilConnected != null
					? new HttpUriReachabilityChecker(this.shippedCheckUntilConnected,
							this.shippedCheckUntilAnswered, this.maxNumberOfParallelNetworkRequests,
							this.maxNumberOfParallelNetworkRequestsPerServer)
					: this.uriReachabilityChecker;

			return new MarkdownService(this.parserAndRendererBuilder.build(), resolvers, unsavedContents,
					reachabilityChecker, validatorsAskedInOrder, anchorValidatorsAskedInOrder,
					this.partsToClose, this.resourceFilter, this.maxNumberOfDocumentsValidatedInParallel);
		}

	}

}
