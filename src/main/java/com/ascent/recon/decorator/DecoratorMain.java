package com.ascent.recon.decorator;

import com.ascent.recon.decorator.decorators.impl.BoldTextDecorator;
import com.ascent.recon.decorator.decorators.impl.ItalicTextDecorator;

public class DecoratorMain {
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
