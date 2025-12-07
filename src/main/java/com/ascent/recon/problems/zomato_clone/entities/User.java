package com.ascent.recon.problems.zomato_clone.entities;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.Getter;

@Data
@AllArgsConstructor
public class User {
	Long id;
	String name;
	String email;
	String password;
	String mobileNumber;
}
