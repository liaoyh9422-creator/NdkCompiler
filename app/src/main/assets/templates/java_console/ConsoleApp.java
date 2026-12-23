import java.util.Scanner;

public class ConsoleApp {
    public static void main(String[] args) {
        Scanner scanner = new Scanner(System.in);

        System.out.println("=== Java 控制台交互程序 ===");
        System.out.println();

        // 年龄判断循环
        for (int i = 1; i <= 5; i++) {
            System.out.print("请输入第" + i + "个人的年龄：");
            int age = scanner.nextInt();

            if (age < 0 || age > 120) {
                System.out.println("年龄无效");
            } else if (age >= 18) {
                System.out.println("成年");
            } else {
                System.out.println("未成年");
            }
        }

        System.out.println();
        System.out.println("=== 计算器 ===");

        while (true) {
            System.out.print("输入第一个数字 (0退出): ");
            int a = scanner.nextInt();
            if (a == 0) break;

            System.out.print("输入运算符 (+ - * /): ");
            String op = scanner.next();

            System.out.print("输入第二个数字: ");
            int b = scanner.nextInt();

            int result = 0;
            switch (op) {
                case "+": result = a + b; break;
                case "-": result = a - b; break;
                case "*": result = a * b; break;
                case "/":
                    if (b != 0) result = a / b;
                    else { System.out.println("除零错误"); continue; }
                    break;
                default: System.out.println("未知运算符"); continue;
            }
            System.out.println(a + " " + op + " " + b + " = " + result);
        }

        System.out.println("程序结束");
        scanner.close();
    }
}