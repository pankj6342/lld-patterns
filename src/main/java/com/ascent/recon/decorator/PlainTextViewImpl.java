package com.ascent.recon.decorator;

public class PlainTextViewImpl implements TextView{
	@Override
	public void render(String text){
		System.out.println(text);
	}
}
