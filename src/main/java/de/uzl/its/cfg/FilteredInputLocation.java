package de.uzl.its.cfg;

import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.stream.Stream;
import sootup.core.frontend.SootClassSource;
import sootup.core.inputlocation.AnalysisInputLocation;
import sootup.core.interceptor.BodyInterceptor;
import sootup.core.model.SourceType;
import sootup.core.types.ClassType;
import sootup.core.views.View;

/**
 * An input location that offers only some of the classes of another one. SootUp gives every class
 * of a location the location's SourceType, so ApplicationScope splits a classpath entry into an
 * application and a library location over the same path, each offering its part (Main). The class
 * sources still name the wrapped location, whose SourceType and body interceptors they get.
 */
final class FilteredInputLocation implements AnalysisInputLocation {

    private final AnalysisInputLocation delegate;
    /** Which classes to offer, by internal name ({@code p/C$D}). */
    private final Predicate<String> offered;

    FilteredInputLocation(AnalysisInputLocation delegate, Predicate<String> offered) {
        this.delegate = delegate;
        this.offered = offered;
    }

    private boolean offers(ClassType type) {
        return offered.test(type.getFullyQualifiedName().replace('.', '/'));
    }

    @Override
    public Optional<? extends SootClassSource> getClassSource(ClassType type, View view) {
        return offers(type) ? delegate.getClassSource(type, view) : Optional.empty();
    }

    @Override
    public Stream<? extends SootClassSource> getClassSources(View view) {
        return delegate.getClassSources(view).filter(source -> offers(source.getClassType()));
    }

    @Override
    public SourceType getSourceType() {
        return delegate.getSourceType();
    }

    @Override
    public List<BodyInterceptor> getBodyInterceptors() {
        return delegate.getBodyInterceptors();
    }

    @Override
    public void close() throws Exception {
        delegate.close();
    }
}
