package mets_r.facility;

/** A routing graph vertex associated with a road and junction. */
public class Node {
	private int ID; // From shape file
	private Junction junction;
	private Road road;

	public Node(int id) {
		this.setID(id);
	}

	public int getID() {
		return ID;
	}

	public void setID(int iD) {
		ID = iD;
	}

	public void setRoad(Road road) {
		this.road = road;
	}

	public void setJunction(Junction junction) {
		this.junction = junction;
	}
}
