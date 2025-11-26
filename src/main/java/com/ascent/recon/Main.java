package com.ascent.recon;

import com.ascent.recon.patterns.structural.decorator.PlainTextViewImpl;
import com.ascent.recon.patterns.structural.decorator.TextView;
import com.ascent.recon.patterns.structural.decorator.decorators.impl.BoldTextDecorator;
import com.ascent.recon.patterns.structural.decorator.decorators.impl.ItalicTextDecorator;

//TIP To <b>Run</b> code, press <shortcut actionId="Run"/> or
// click the <icon src="AllIcons.Actions.Execute"/> icon in the gutter.
public class Main {
	public static void main(String[] args) {
		String text = "Hello, World!";
		TextView plainTextView = new PlainTextViewImpl();
		// Render plain text
		System.out.println("Plain Text:");
		plainTextView.render(text);
		// Render bold text using decorator
		System.out.println("\nBold Text:");
		TextView boldTextView = new BoldTextDecorator(plainTextView);
		boldTextView.render(text);

		// Render BoldItalic text using decorator
		System.out.println("\nBoldItalic Text:");
		TextView boldItalicTextView = new ItalicTextDecorator(new BoldTextDecorator(plainTextView));
		boldItalicTextView.render(text);

	}
}