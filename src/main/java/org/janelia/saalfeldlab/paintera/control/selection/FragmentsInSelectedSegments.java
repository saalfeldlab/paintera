package org.janelia.saalfeldlab.paintera.control.selection;

import gnu.trove.set.TLongSet;
import gnu.trove.set.hash.TLongHashSet;
import org.janelia.saalfeldlab.fx.ObservableWithListenersList;

public class FragmentsInSelectedSegments extends ObservableWithListenersList {

	private final SelectedSegments activeSegments;

	private TLongHashSet selectedFragments = new TLongHashSet();

	public FragmentsInSelectedSegments(final SelectedSegments activeSegments) {

		super();
		this.activeSegments = activeSegments;
		this.activeSegments.addListener(a -> update());
		this.activeSegments.getAssignment().addListener(a -> update());
	}

	public long[] getFragments() {

		return this.selectedFragments.toArray();
	}

	public SelectedSegments getSelectedSegments() {

		return this.activeSegments;
	}

	private void update() {

		final TLongSet selectedSegments = activeSegments.getSegments();
		final TLongHashSet newFragments;
		synchronized (selectedSegments) {
			newFragments = activeSegments.getAssignment().getFragments(selectedSegments);
		}
        this.selectedFragments = newFragments;
		stateChanged();
	}

	public boolean contains(final long id) {

		return this.selectedFragments.contains(id);
	}

}
