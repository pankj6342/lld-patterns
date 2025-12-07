package com.ascent.recon.problems.zomato_clone.enums;

public enum City {
	BENGALURU("Karnataka"),
	MUMBAI("Maharastra"),
	DELHI("Delhi");

	final String state;

	City(String state) {
		this.state = state;
	}
}
