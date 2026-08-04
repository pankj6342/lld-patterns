package com.ascent.recon;

public class TestApp {

	public interface IPizza {
		int getPrice();
		String getName();
	}

	public static class BasePizza implements IPizza {
		int price;
		String name;

		public BasePizza(int price, String name) {
			this.price = price;
			this.name = name;
		}

		@Override
		public int getPrice() {
			return this.price;
		}

		@Override
		public String getName() {
			return this.name;
		}
	}

	public abstract static class BaseDecorator implements IPizza {
		private final IPizza pizza;

		public BaseDecorator(IPizza pizza){
			this.pizza = pizza;
		}

		@Override
		public int getPrice() {
			return pizza.getPrice();
		}

		@Override
		public String getName() {
			return pizza.getName();
		}
	}

	public static class CheeseDecorator extends BaseDecorator {
		public CheeseDecorator(IPizza pizza) {
			super(pizza);
		}

		@Override
		public int getPrice(){
			return super.getPrice() + 100;
		};

		@Override
		public String getName(){
			return super.getName() + ", Cheese";
		}
	}

	public static class ToppingDecorator extends BaseDecorator {
		public ToppingDecorator(IPizza pizza) {
			super(pizza);
		}

		@Override
		public int getPrice(){
			return super.getPrice() + 50;
		};

		@Override
		public String getName(){
			return super.getName() + ", Toppings";
		}
	}

	public static void print(IPizza pizza){
		System.out.println(pizza.getName() + " $" + pizza.getPrice());
	}

	public static void main(String[] args) {
		IPizza regularPizza = new BasePizza(200, "Regular pizza");
		IPizza cheesePizza = new CheeseDecorator(regularPizza);
		IPizza cheeseAndToppingPizza = new ToppingDecorator(cheesePizza);
		print(regularPizza);
		print(cheesePizza);
		print(cheeseAndToppingPizza);
	}
}
