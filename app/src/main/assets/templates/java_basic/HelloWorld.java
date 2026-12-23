public class HelloWorld {
    public static void main(String[] args) {
        System.out.println("Hello from Java on Android!");
        System.out.println("Arguments: " + args.length);
        for (int i = 0; i < args.length; i++) {
            System.out.println("  arg[" + i + "]: " + args[i]);
        }

        // 基本运算演示
        int sum = 0;
        for (int i = 1; i <= 100; i++) {
            sum += i;
        }
        System.out.println("Sum of 1..100 = " + sum);

        // 字符串操作
        StringBuilder sb = new StringBuilder();
        sb.append("Java ").append("on ").append("Android");
        System.out.println(sb.toString());
    }
}