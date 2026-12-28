package mets_r.facility;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import mets_r.ContextCreator;
import mets_r.runtime.ModelContext;
import mets_r.spatial.Geography;

/** Stores facilities by ID alongside their spatial index. */
public class FacilityContext<T> extends ModelContext<T> {
	private final Map<Integer, T> facilityDictionary = new LinkedHashMap<>();
	private final Geography<T> geography = new Geography<>();

	public FacilityContext(String facilityName) {
		super(facilityName);
	}

	public Geography<T> getGeography() {
		return geography;
	}

	public int size() {
		return facilityDictionary.size();
	}

	public T get(int ID) {
		return this.facilityDictionary.get(ID);
	}

	public boolean contains(int ID) {
		return this.facilityDictionary.containsKey(ID);
	}

	/** Live view in registration order. */
	public Collection<T> getAll(){
		return this.facilityDictionary.values();
	}

	public List<Integer> getIDList(){
		List<Integer> facilityIDList = new ArrayList<>(this.facilityDictionary.keySet());
		return facilityIDList;
	}

	/** Replacing an ID removes the old geometry. The caller places the new facility. */
	public void put(int ID, T newFacility) {
		T previous = facilityDictionary.put(ID, newFacility);
		if (previous != null && previous != newFacility) {
			ContextCreator.logger.warn("Facility with ID: " + ID + " already exists.");
			geography.remove(previous);
		}
	}

	public void remove(int ID) {
		T facility = this.facilityDictionary.remove(ID);
		if (facility != null) {
			geography.remove(facility);
		}
	}
}
